package com.xlm.aperiolite.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.speech.SpeechRecognizer
import com.xlm.aperiolite.data.LogRedact
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.defaultTools
import com.xlm.aperiolite.tools.safe
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Aperio 只有聊天、工作两区，不做多余分组（工作区分组不吸收）。
 * 核心四条硬规矩：能直达就直达、直接执行（支付购买类先确认）、失败明说、一键停止。
 */
data class CapabilityItem(val name: String, val ready: Boolean, val note: String)

/**
 * 任务开始时扫一遍系统本身有的能力，充分利用、不瞎猜：
 * 直达工具、办事通道、账号、语音输入、悬浮窗、插件。
 * 结果缓存 5 分钟，开关/权限变化后由界面层 invalidate，不拖慢任务。
 */
private val CAPABILITY_NEWLINE_RE = Regex("[\\r\\n]+")

object CapabilityScanner {
    private const val CACHE_MS = 5 * 60 * 1000L
    @Volatile private var cachedAt = 0L
    private var cached: List<CapabilityItem> = emptyList()
    private var cachedKey = 0

    fun invalidate() { cachedAt = 0L; cachedKey = 0 }

    @Synchronized
    fun scan(
        ctx: Context,
        tools: List<Tool>,
        accountNotes: List<CapabilityItem> = emptyList(),
        force: Boolean = false
    ): List<CapabilityItem> {
        // 缓存必须认入参：工具清单/账号说明变了就重扫，不能拿旧
        // 结果糊弄新状态。键用滚动哈希，不拼上百个工具名的长串。
        var key = tools.size
        for (tool in tools) {
            val t = tool.safe()
            key = key * 31 + t.nameEn.hashCode()
            key = key * 31 + if (t.available()) 1 else 0
            key = key * 31 + t.description.hashCode()
        }
        for (note in accountNotes) {
            key = key * 31 + note.name.hashCode()
            key = key * 31 + if (note.ready) 1 else 0
            key = key * 31 + note.note.hashCode()
        }
        // 通道/语音/悬浮窗/插件开关变化也要作废缓存，不能只认
        // 工具名拿 5 分钟前的状态糊弄（探测都是只读轻量检查）
        val channelProbe = try {
            ChannelPolicy.probe(ctx)
        } catch (_: Exception) { emptyList() }
        for (ch in channelProbe) {
            key = key * 31 + ch.channel.label.hashCode()
            key = key * 31 + if (ch.ready) 1 else 0
            key = key * 31 + ch.note.hashCode()
        }
        key = key * 31 + if (try {
                SpeechRecognizer.isRecognitionAvailable(ctx)
            } catch (_: Exception) { false }) 1 else 0
        key = key * 31 + if (OverlayReserve.canDraw(ctx)) 1 else 0
        for (tool in PluginRegistry.activeTools())
            key = key * 31 + tool.safe().nameEn.hashCode()
        val now = System.currentTimeMillis()
        if (!force && cached.isNotEmpty() && key == cachedKey &&
            now - cachedAt < CACHE_MS) return cached
        val items = ArrayList<CapabilityItem>(tools.size + 8)
        tools.forEach { raw ->
            val t = raw.safe()
            val ok = t.available()
            items += CapabilityItem("工具·${t.name}", ok,
                if (ok) t.description else "当前不可用")
        }
        // 单个探测抛异常只少报这一项，不拖垮整次扫描
        if (channelProbe.isEmpty()) {
            items += CapabilityItem("通道", false, "通道状态探测失败")
        } else channelProbe.forEach {
            items += CapabilityItem("通道·${it.channel.label}", it.ready, it.note)
        }
        items += accountNotes
        val voiceOk = try { SpeechRecognizer.isRecognitionAvailable(ctx) } catch (_: Exception) { false }
        items += CapabilityItem("语音输入", voiceOk,
            if (voiceOk) "系统语音识别可用，点麦克风说话" else "本机没有可用的语音识别服务")
        val overlayOk = OverlayReserve.canDraw(ctx)
        items += CapabilityItem("悬浮窗", overlayOk,
            if (overlayOk) "已授权，可在权限页开启光点" else "未授权，需要时在设置里开启")
        val pluginTools = PluginRegistry.activeTools()
        items += CapabilityItem("插件", pluginTools.isNotEmpty(),
            if (pluginTools.isEmpty()) "暂无已启用插件"
            else "已启用 " + pluginTools.size + " 个工具：" +
                pluginTools.take(12).joinToString("、") { it.safe().name } +
                if (pluginTools.size > 12) " 等" else "")
        cached = items; cachedAt = now; cachedKey = key
        return items
    }

    /**
     * 给模型的能力说明。纯聊天模型绝不能收到整份「工具·…」清单：
     * 它没有真调用通道，只会把清单和调用过程写成正文冒充执行。
     * 这类模型只告诉它办不了、该让用户说什么直达触发词。
     */
    fun summaryForModel(
        items: List<CapabilityItem>, canCallTools: Boolean = true
    ): String {
        if (!canCallTools) return "当前模型不能调用工具：不要列工具清单，" +
            "不要写「工具·…」，不要声称正在搜索、打开应用或执行。" +
            "也不要编造「只有核心 4 个工具、插件不在接口里」之类分层；" +
            "核心和插件工具都在本机同一份清单里，只是当前纯聊天模型" +
            "没有真调用通道。用户要办事或查实时信息时，明说当前模型办不了，" +
            "先结合上下文理解他的意思，能答先答；本地直达工具已在" +
            "你之前筛过，真执行不了只明说这次没办成、卡在哪，" +
            "不许让用户换模型、不许教用户换说法。"
        // 工具清单已经在接口 tools 参数里逐个给了，系统提示再列
        // 一遍上百个中文名纯属重复占上下文，还给模型正文仿冒
        // 「工具·…」提供素材。这里只报数量、通道/账号等非工具
        // 能力和暂不可用项，模型照 tools 参数真调用。
        var readyTools = 0
        val readyOther = mutableListOf<String>()
        val notReady = mutableListOf<String>()
        for (item in items) {
            // 没换行不跑正则（上百项每发一句扫一遍）
            val name = (if ('\n' in item.name || '\r' in item.name)
                item.name.replace(CAPABILITY_NEWLINE_RE, " ")
            else item.name).take(40)
            when {
                item.ready && name.startsWith("工具·") -> readyTools++
                item.ready -> readyOther += name
                else -> notReady += name
            }
        }
        return "本机可用工具 " + readyTools +
            " 个，已在接口工具清单中给出；其他可用能力：" +
            readyOther.joinToString("、").ifEmpty { "无" } +
            "。暂不可用：" +
            notReady.take(12).joinToString("、").ifEmpty { "无" } +
            (if (notReady.size > 12)
                " 等 " + notReady.size + " 项" else "") +
            "。接口清单里的核心工具和插件工具同等可通过 tool_calls " +
            "真调用，不存在只有核心几个、插件只能直达或不在会话接口里" +
            "这回事；禁止编造服务端/中转分层。需要工具时只能通过接口 " +
            "tool_calls 真调用，禁止在正文写工具名冒充调用；" +
            "不可用的不要假装能办，说明卡在哪、怎么开启。"
    }
}

/** 悬浮窗权限探测与引导（云朵窗本体在 ui/FloatingDot.kt）。 */
object OverlayReserve {
    fun canDraw(ctx: Context): Boolean = try {
        Settings.canDrawOverlays(ctx)
    } catch (_: Exception) { false }

    fun guideIntent(ctx: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:" + ctx.packageName)
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun statusText(ctx: Context): String =
        if (canDraw(ctx)) "悬浮窗：已授权，可开启流光光点（贴边半隐藏，点开小窗，长按说话，拖到底部隐藏）"
        else "悬浮窗：未授权，点「去开启」在系统设置里允许 Aperio 显示在其他应用上层"
}

/**
 * 填入/录入类指令直达（2026-12-22 真机大病：用户说
 * 「<信息> 填入口腔就诊登记工具」，AP 回整屏能力清单、
 * 还去找文件搜原话，就是没路由到已装的登记插件）。
 * 规矩：说「填入/录入/记入/登记到 X」+结构化信息时，
 * 先在已装工具（尤其外装代码插件 toolpkg）里按名字找
 * 对应录入工具，找到直接把信息交给它真填并回读确认；
 * 找不到且目标是具体登记类工具时明说没装对应插件给
 * 出路，不落模型乱调能力清单/找文件。内置口腔已删
 * 不加回——这里只路由到用户外装插件，不复活内置功能。
 * 泛目标（表格/文档/备忘录…）不劫持，落回模型理解。
 */
object RecordEntryRouter {
    data class Parsed(val target: String, val content: String,
                      val strongVerb: Boolean)

    private val STRONG_VERBS = listOf(
        "填入", "填到", "录入到", "录入", "记入",
        "登记到", "登记进", "填进")
    private val WEAK_VERBS = listOf("存入", "添加到", "加到", "记到")
    private val GENERIC_TARGETS = setOf(
        "表格", "文档", "文件", "备忘录", "记事本", "笔记",
        "剪贴板", "日历", "待办", "清单", "列表", "表单",
        "输入框", "网页", "网站", "相册", "收藏", "文件夹",
        "桌面", "手机", "电脑", "这里", "里面", "系统")
    private val KNOWN_APPS = setOf(
        "微信", "qq", "支付宝", "淘宝", "京东", "抖音",
        "美团", "微博", "小红书", "浏览器", "设置", "相机")
    private val ENTRY_WORDS = listOf(
        "登记", "录入", "台账", "档案", "病历", "就诊",
        "账本", "库存", "考勤", "会员", "客户", "订单",
        "记录", "名册", "花名册")
    private val META_TOOLS = setOf(
        "capability_list", "check_app", "find_file",
        "list_files", "open_app", "app_operate", "screen",
        "web_search", "read_file", "file_info")

    /** 目标名归一：剥「工具/app/应用/插件」后缀与标点空格。 */
    fun targetCore(raw: String): String {
        var s = raw.trim().trim('，', '。', '！', '？', '!', '?',
                '、', '：', ':', '；', ';', '「', '」', '"', '\'', ' ')
            .replace(Regex("\\s+"), "")
        for (p in listOf("我的", "这个", "那个"))
            s = s.removePrefix(p)
        // 动作词不进目标名：「填入口腔登记」目标是口腔登记，
        // 不是「填入登记」；长动词先剥，剥完至少剩 2 字
        var verbStripped = true
        while (verbStripped) {
            verbStripped = false
            for (v in (STRONG_VERBS + WEAK_VERBS)
                    .sortedByDescending { it.length }) {
                if (s.length > v.length + 1 && s.startsWith(v)) {
                    s = s.removePrefix(v); verbStripped = true
                }
            }
        }
        var changed = true
        while (changed) {
            changed = false
            for (suf in listOf("工具", "app", "App", "APP",
                    "应用", "插件", "软件", "程序")) {
                if (s.length > suf.length && s.endsWith(suf)) {
                    s = s.removeSuffix(suf); changed = true
                }
            }
        }
        return s
    }

    private fun cleanContent(raw: String): String {
        // 礼貌/请求头不进信息本体：「能不能帮我把张三…填入」
        // 「请把张三…填入」交给插件的只能是张三那段，
        // 不然插件解析姓名项目全错位
        var s = raw.trim().trim('，', '。', '；', ';', '、', ' ')
        var politeStripped = false
        var changed = true
        while (changed) {
            changed = false
            for (p in listOf("能不能帮我", "可不可以帮我",
                    "可以帮我", "能帮我", "请帮我", "麻烦你",
                    "帮我", "请")) {
                if (s.length > p.length && s.startsWith(p)) {
                    s = s.removePrefix(p).trim()
                        .trim('，', '。', '；', ';', '、', ' ')
                    politeStripped = true
                    changed = true
                }
            }
            // 只剥礼貌头后面的「把」结构，不剥信息本身的把字
            if (politeStripped && s.length > 1 && s.startsWith("把")) {
                s = s.removePrefix("把").trim()
                changed = true
            }
        }
        return s
    }

    /**
     * 解析填入类说法。认三种形状（字段顺序乱也认，内容
     * 原样交给插件解析）：「把<信息>填入<X>」、
     * 「<信息> 填入<X>」、「填入<X>：<信息>」。
     * 疑问/讨论（怎么填入/填入是什么意思/…吗）不认；
     * 请求式疑问（能不能帮我填入…）照办。
     */
    fun parse(text: String): Parsed? {
        val t = text.trim()
        if (t.isEmpty() || t.length > 500) return null
        if (DirectRouter.isNegated(t)) return null
        val head = t.take(30)
        if (listOf("怎么", "如何", "为什么", "是什么",
                "教程", "区别", "原理").any { it in head })
            return null
        if (t.endsWith("吗") || t.endsWith("吗？") ||
            t.endsWith("吗?")) return null
        // 请求式前缀剥掉再认形状：「能不能帮我填入口腔
        // 登记：张三」以前形状三认不出、形状二把冒号后
        // 信息吞进目标名，找不到插件。否定/概念检查已在
        // 上面看过原话，剥前缀不会把疑问讨论放进来。
        var body = t
        var stripped = true
        while (stripped) {
            stripped = false
            for (p in listOf("能不能帮我", "可不可以帮我",
                    "可以帮我", "能帮我", "请帮我", "麻烦你",
                    "帮我", "请")) {
                if (body.length > p.length &&
                    body.startsWith(p)) {
                    body = body.removePrefix(p).trim()
                    stripped = true
                }
            }
        }
        val verbs = STRONG_VERBS + WEAK_VERBS
        val verbAlt = verbs.joinToString("|")
        // 形状一：把<信息><动词><目标>
        Regex("^把(.+?)($verbAlt)([^，。；;]+)$")
            .find(body)?.let { m ->
                val target = m.groupValues[3].trim()
                if (target.length in 1..24)
                    return Parsed(target,
                        cleanContent(m.groupValues[1]),
                        m.groupValues[2] in STRONG_VERBS)
            }
        // 形状三：<动词><目标>[:：，, ]<信息> 或只有目标
        for (v in verbs) {
            if (!body.startsWith(v)) continue
            val rest = body.removePrefix(v).trim()
            if (rest.isEmpty()) return null
            val sep = rest.indexOfFirst {
                it in "：:，,、；;\n" }
            return if (sep > 0) {
                val target = rest.substring(0, sep).trim()
                if (target.length !in 1..24) null
                else Parsed(target,
                    cleanContent(rest.substring(sep + 1)),
                    v in STRONG_VERBS)
            } else {
                // 「填入口腔登记 张三 男」：空格分目标与信息；
                // 没空格整段是目标、信息缺失（后面只问缺的）
                val sp = rest.indexOf(' ')
                if (sp > 0 && rest.substring(0, sp).length <= 24)
                    Parsed(rest.substring(0, sp).trim(),
                        cleanContent(rest.substring(sp + 1)),
                        v in STRONG_VERBS)
                else if (rest.length <= 24)
                    Parsed(rest, "", v in STRONG_VERBS)
                else null
            }
        }
        // 形状二：<信息><动词><目标>（信息在前、目标收尾）
        Regex("^(.+?)($verbAlt)([^，。；;]+)$")
            .find(body)?.let { m ->
                val target = m.groupValues[3].trim()
                val content = cleanContent(m.groupValues[1])
                if (target.length in 1..24 && content.isNotEmpty())
                    return Parsed(target, content,
                        m.groupValues[2] in STRONG_VERBS)
            }
        return null
    }

    /** needle 的字按顺序全在 hay 里（简称抽字对全名）。 */
    private fun isSubsequence(needle: String, hay: String): Boolean {
        var i = 0
        for (c in hay) if (i < needle.length && needle[i] == c) i++
        return i == needle.length
    }

    /** 在已装工具里找对应录入工具：名字对上优先，外装
     *  代码插件（script_）与带登记/录入字样的加分。 */
    fun findTool(tools: List<Tool>, target: String): Tool? {
        val core = targetCore(target)
        if (core.length < 2) return null
        var best: Tool? = null
        var bestScore = 0
        var secondScore = 0
        for (raw in tools) {
            val tool = raw.safe()
            if (tool.nameEn in META_TOOLS ||
                tool.risk == Risk.BLOCK || !tool.available())
                continue
            val nameCore = targetCore(tool.name)
            var score = when {
                nameCore == core -> 100
                nameCore.length >= 2 &&
                    (nameCore.contains(core) ||
                        core.contains(nameCore)) -> 80
                // 简称对全名：「口腔登记」是「口腔就诊登记」
                // 抽掉中间字，用户口头都这么叫，必须命中
                // 同一插件；至少 3 字防「登记」乱认
                core.length >= 3 &&
                    isSubsequence(core, nameCore) -> 85
                nameCore.length >= 3 &&
                    isSubsequence(nameCore, core) -> 85
                tool.name.contains(core) -> 70
                tool.description.contains(core) -> 40
                else -> 0
            }
            if (score == 0) continue
            if (tool.nameEn.startsWith("script_")) score += 15
            if (ENTRY_WORDS.any {
                    it in tool.name || it in tool.description })
                score += 10
            if (score > bestScore) {
                secondScore = bestScore
                bestScore = score; best = tool
            } else if (score > secondScore) secondScore = score
        }
        // 描述里提一句不算对上：要么名字对上，要么外装
        // 插件+登记类字样双证据；两家咬太紧不乱选
        if (bestScore < 65) return null
        if (secondScore >= 70 && bestScore - secondScore < 5)
            return null
        return best
    }

    /** 目标是否具体到值得明说「没装对应插件」：登记类
     *  字样、原话带工具/app 后缀，或信息带结构化字段。
     *  泛目标与已知应用不劫持，落回模型/开应用路径。 */
    fun isSpecificTarget(p: Parsed): Boolean {
        val core = targetCore(p.target)
        if (core.length < 2 || core in GENERIC_TARGETS ||
            core.lowercase() in KNOWN_APPS) return false
        if (!p.strongVerb &&
            ENTRY_WORDS.none { it in core }) return false
        return ENTRY_WORDS.any { it in core } ||
            listOf("工具", "app", "App", "应用", "插件")
                .any { p.target.endsWith(it) } ||
            Regex("\\d").containsMatchIn(p.content)
    }

    /**
     * 直达判定：找到插件→包装成真填工具（只传信息本体，
     * 结果带回读确认）；没找到但目标具体→明说没装的
     * 占位工具；其余返回 null 落回正常路由/模型。
     */
    fun route(text: String, tools: List<Tool>): Tool? {
        val p = parse(text) ?: return null
        val core = targetCore(p.target)
        if (core in GENERIC_TARGETS ||
            core.lowercase() in KNOWN_APPS) return null
        findTool(tools, p.target)?.let {
            return RecordEntryTool(it, p)
        }
        return if (isSpecificTarget(p))
            RecordEntryMissingTool(p) else null
    }
}

/** 真填包装：信息本体交给插件工具，结果回读确认；
 *  信息缺失只问缺的，不把整句原话塞给插件乱解析。 */
class RecordEntryTool(
    private val delegate: Tool,
    private val parsed: RecordEntryRouter.Parsed
) : Tool {
    override val name: String get() = delegate.name
    override val nameEn: String get() = delegate.nameEn
    override val description: String get() = delegate.description
    override val paramsSchema: String get() = delegate.paramsSchema
    override val risk: Risk get() = delegate.risk
    override fun available(): Boolean = delegate.available()
    override fun match(text: String): Boolean =
        RecordEntryRouter.parse(text) != null
    override fun describe(text: String): String =
        "填入「" + delegate.name + "」：" +
            parsed.content.take(40).ifEmpty { "（缺要填的信息）" }
    override fun run(ctx: Context, text: String): ToolResult {
        if (parsed.content.length < 2) return ToolResult(false,
            "还没填入「" + delegate.name +
                "」：缺要填的信息。把姓名、项目、金额这些发我，" +
                "我直接填进去，不用换说法。")
        val r = delegate.run(ctx, parsed.content)
        return when {
            r.ok && parsed.content.take(12) !in r.text ->
                ToolResult(true, r.text.trimEnd() +
                    "\n已填入「" + delegate.name + "」：" +
                    parsed.content.take(60))
            r.ok -> r
            "没填" in r.text || "未填" in r.text -> r
            else -> ToolResult(false,
                "没填入「" + delegate.name + "」：" + r.text)
        }
    }
}

/** 没装对应插件时明说+出路，不落模型乱调清单找文件。 */
class RecordEntryMissingTool(
    private val parsed: RecordEntryRouter.Parsed
) : Tool {
    override val name = "填入登记"
    override val nameEn = "record_entry_missing"
    override val description = "填入类指令没找到对应插件时明说"
    override val paramsSchema =
        "{\"type\":\"object\",\"properties\":{}}"
    override val risk: Risk get() = Risk.SAFE
    override fun match(text: String): Boolean = false
    override fun describe(text: String): String =
        "填入「" + parsed.target + "」"
    override fun run(ctx: Context, text: String): ToolResult =
        ToolResult(false,
            "没填入：本机没装能填入「" + parsed.target +
                "」的插件工具。装好对应插件（插件页导入）后" +
                "把这句话再发一次就直接填；或者打开那个应用，" +
                "我帮你操作填进去。")

}

/**
 * 上一轮任务没办成后的短句追问承接（2026-12-22 真机：
 * 填入失败后用户问「？？接入app」，AP 把它当新指令去
 * 查同名应用、还教用户换说法）。追问短句先承接上一条
 * 用户任务重试正确路径，不查同名应用、不教换说法。
 */
object FollowUpLogic {
    private val MARKERS = listOf(
        "？？", "??", "为什么没", "怎么没", "咋没", "没填",
        "没接入", "接入app", "接入应用", "没办成", "没成功",
        "咋回事", "怎么回事", "没反应", "不行啊", "没进去",
        "没弄好", "还没好")
    // 与 RoutePriority 的追问形状对齐：换个办法/再试试/
    // 不对/不行也是追问上一件。只认整句（可带语气尾巴），
    // 不做子串匹配——「不对，是李四」是纠正新信息，
    // 不能把上一条原样重试；「换个办法打开微信」是新指令。
    private val EXACT = setOf(
        "？", "?", "？？", "??", "！？", "？！", "…",
        "然后呢", "所以呢", "呢",
        "怎么了", "咋了", "换个办法", "换一种办法",
        "换个办法试试", "再试试", "试试别的", "不对", "不行")

    fun isFollowUp(text: String, prevUserText: String?): Boolean {
        val t = text.trim()
        val prev = prevUserText?.trim().orEmpty()
        if (t.isEmpty() || t.length > 24 || prev.length < 4)
            return false
        // 上一条本身是追问/问功能，不拿它当任务重试
        if (prev.length <= 24 &&
            (MARKERS.any { it in prev } || prev in EXACT))
            return false
        if (listOf("有什么工具", "有哪些工具", "有什么功能",
                "你能做什么").any { it in prev }) return false
        val lower = t.lowercase().replace(" ", "")
        // 语气尾巴不影响整句形状：「换个办法吧」「再试试啊」
        val bare = t.trimEnd('吧', '啊', '呀', '。', '！', '!')
        return t in EXACT || bare in EXACT ||
            MARKERS.any { it in lower }
    }

    /**
     * 追问重试后还是同一失败：不原样复读。说明已自动
     * 重试自救、仍卡同一步，把原失败里的一步出路保留
     * 但换说法领起（真机：追问「？」原样重复失败文案）。
     */
    fun escalateIfRepeated(prevAssistant: String?,
                           newText: String): String {
        val prev = prevAssistant.orEmpty()
        val core = newText.trim()
        if (core.isEmpty() || prev.isEmpty()) return newText
        val repeated = core in prev ||
            prev.replace(Regex("^【[^】]*】"), "").trim() == core
        if (!repeated) return newText
        return "刚才那件我已经自动重试并自救过一遍，还是" +
            "卡在同一步，没办成。卡点是：" + core +
            "\n按上面那一步处理完，把原话再发一次就" +
            "直接办，不用换说法。"
    }

    /** 追问时要重试的上一条任务原话；不是追问返回 null。 */
    fun retryText(text: String,
                  userHistory: List<String>): String? {
        val prev = userHistory.lastOrNull {
            it.isNotBlank() && it.trim() != text.trim()
        } ?: return null
        return if (isFollowUp(text, prev)) prev.trim() else null
    }
}

/**
 * 第一层：直达路由，关键词命中直接走工具，不靠模型，纯聊天模型也能办事。
 * 单个工具 available/match 抛异常只跳过它；返回统一包 SafeTool，
 * 后面确认卡 describe、执行 run 都不会被坏插件拖闪退。
 * 禁止级（BLOCK）只在没有别的可用工具命中时才返回，让界面明说拒绝，
 * 不让一个禁止级插件挡住本来能办的核心工具。
 */
object DirectRouter {
    private val NEGATIVE_WORDS =
        listOf("不要", "别", "不用", "不喜欢", "不想", "禁止", "不许")
    // 这些含否定字但不是禁止办事，先摘掉再判。「别」是
    // 子串匹配，复合词不摘会误伤：「识别一下这张图」
    // 「特别说明，打开微信」「区别在哪」曾被判成叫停，
    // 直达不走、模型调任何工具都被硬闸门拦。「要不要」
    // 是疑问不是不要，摘掉后由疑问守卫接（见 QUESTION_WORDS）。
    // 真禁止仍拦：「别识别错了」摘掉识别后还剩「别」。
    private val NEGATIVE_EXCEPTIONS =
        listOf("不要紧", "别担心", "别忘了", "别忘记", "不用谢",
            "不客气", "别客气", "要不要",
            "特别", "区别", "别人", "告别", "类别", "性别",
            "识别", "别墅", "别致", "分别", "差别", "级别",
            "别名", "派别", "别称", "送别", "久别", "别离",
            "别扭")
    private val PART_SPLIT_RE =
        Regex("[；;。\\n，,、]|然后|接着|顺便|还有")
    // 疑问句式：问能不能/是不是/…吗 是在问，不是在下令。
    // 这类句子只许只读 SAFE 工具直达（查电量/搜索），动作类
    // （打开/拍照/下一首/电脑关机…）落回模型理解，不误执行。
    private val QUESTION_WORDS = listOf(
        "能不能", "可不可以", "是否", "会不会", "是不是",
        "为什么", "为何", "怎么回事", "什么意思", "有什么用",
        "是什么", "要不要", "行不行", "好不好", "对不对")
    // 「怎么/如何」问方式也是疑问（「微信怎么打开」不误
    // 执行），但只看句首附近：正文提示词里的「少女怎么
    // 回眸」是画面内容，整句扫描会误拦生成。句首已是
    // 明确动作（生成/打开…）时后面的怎么多半是内容/追问
    // 细节，不按疑问拦；结尾「怎么办/怎么弄」仍是疑问。
    private val HOW_WORDS = listOf("怎么", "如何")
    private val HOW_ENDINGS = listOf(
        "怎么办", "怎么弄", "怎么做", "怎么搞", "如何是好")
    private val IMPERATIVE_HEADS = listOf(
        "生成", "制作", "画", "打开", "删除", "删掉", "保存",
        "发送", "翻译", "搜索", "填入", "录入", "登记")
    // 标 Risk.SAFE 但含写分支的工具：疑问句不许直达真执行
    // （2026-12-17 全功能模拟审计发现：「删除对话…吗」会真删）。
    private val QUESTION_WRITE_TOOLS = setOf(
        "chat_manage", "memory_tools", "qualifier_tools",
        "worldbook_manage",
        "skill_manage", "goal_plan", "coding_suite",
        "context_limiter", "custom_prompt", "workspace_bind",
        "tts_settings", "chat_branch", "proactive_messages",
        "agent_mode", "diagnostics_export", "browser_scroll",
        // 存储清理标 SAFE 但含真删分支：疑问句不许直达删
        "storage_advice")
    // 内容型/动作型句首触发词 -> 工具：句首已经说清办什么，
    // 正文里再出现「电量/现在几点」这类 SAFE 子串也不能抢。
    // 如「翻译电量」是翻译、「搜索现在几点」是搜索、
    // 「在电脑上打字 电量」是打字、「明天7点提醒我查电量」是提醒。
    // 长词在前，免得「打开」先于「打开手电筒」命中。
    private val HEAD_TOOLS: List<Pair<String, String>> = listOf(
        // 限定词命令句首优先：免得「记住这条限定…」被记忆
        // 工具的「记住」先接走存成普通记忆
        "记住这条限定" to "qualifier_tools",
        "加一条限定词" to "qualifier_tools",
        "添加限定词" to "qualifier_tools",
        "删掉限定词" to "qualifier_tools",
        "删除限定词" to "qualifier_tools",
        "关掉限定词" to "qualifier_tools",
        "打开限定词" to "qualifier_tools",
        "列出限定词" to "qualifier_tools",
        "恢复默认限定词" to "qualifier_tools",
        "导出全部插件" to "plugin_file_io",
        "导出所有插件" to "plugin_file_io",
        "在浏览器打开" to "browser_open",
        "浏览器打开" to "browser_open",
        "网页填写" to "browser_fill",
        "网页点击" to "browser_click",
        "网页多步" to "browser_steps",
        "删除下载目录" to "delete_files",
        "删除文件" to "delete_files", "删掉文件" to "delete_files",
        "删除安装包" to "delete_files", "清理安装包" to "delete_files",
        "删除apk" to "delete_files", "删掉apk" to "delete_files",
        "删除副本" to "delete_files", "清理副本" to "delete_files",
        "移动文件" to "move_file", "复制文件" to "copy_file",
        "拷贝文件" to "copy_file", "写文件" to "write_file",
        "写入文件" to "write_file", "新建文件夹" to "make_directory",
        "创建文件夹" to "make_directory",
        "终端执行" to "terminal", "运行命令" to "terminal",
        "Shizuku执行" to "shizuku_cmd", "shizuku执行" to "shizuku_cmd",
        "根执行" to "root_cmd", "用根执行" to "root_cmd",
        "创建工作流" to "workflow_manage",
        "新建工作流" to "workflow_manage",
        "新建自动化" to "workflow_manage",
        "建计划" to "long_task_plan", "新建计划" to "long_task_plan",
        "新建日程" to "add_calendar", "加日程" to "add_calendar",
        "发短信给" to "sms_compose", "给号码发短信" to "sms_compose",
        "打电话给" to "dial", "拨打" to "dial",
        "导航到" to "navigate", "导航去" to "navigate",
        "带我去" to "navigate",
        // 视频去水印句首登记排图片去水印前：明说视频的不被
        // 图片工具抢（长词在前，免得短词先命中）
        "视频去水印" to "remove_video_watermark",
        "去掉视频水印" to "remove_video_watermark",
        "去除视频水印" to "remove_video_watermark",
        "把视频里的水印去掉" to "remove_video_watermark",
        "去掉视频里的水印" to "remove_video_watermark",
        "把视频水印去掉" to "remove_video_watermark",
        "视频水印去掉" to "remove_video_watermark",
        "这个视频去水印" to "remove_video_watermark",
        "这条视频去水印" to "remove_video_watermark",
        "去水印" to "remove_watermark", "去除水印" to "remove_watermark",
        "去掉水印" to "remove_watermark", "把水印去掉" to "remove_watermark",
        "照片去水印" to "remove_watermark", "图片去水印" to "remove_watermark",
        // 去界面/贴纸/裁剪本地直达（2026-12-22 真机：附抖音截图
        // 说「去除多余的部分，还有贴纸」没触发，落模型回没通道）
        "去除多余的部分" to "image_crop", "去掉多余的部分" to "image_crop",
        "去除多余部分" to "image_crop", "去掉多余部分" to "image_crop",
        "去除贴纸" to "image_crop", "去掉贴纸" to "image_crop",
        "删掉贴纸" to "image_crop", "去除抖音界面" to "image_crop",
        "去掉抖音界面" to "image_crop", "去除截图边框" to "image_crop",
        "去掉截图边框" to "image_crop", "只留中间" to "image_crop",
        "只留画面" to "image_crop", "只保留画面" to "image_crop",
        "裁剪图片" to "image_crop", "裁剪照片" to "image_crop",
        "裁剪" to "image_crop", "裁掉" to "image_crop",
        "向右转" to "image_rotate", "向左转" to "image_rotate",
        "左右翻转" to "image_rotate", "上下翻转" to "image_rotate",
        "上下颠倒" to "image_rotate", "旋转图片" to "image_rotate",
        "旋转照片" to "image_rotate", "转正" to "image_rotate",
        "加滤镜" to "image_filter", "暖色滤镜" to "image_filter",
        "磨皮" to "image_filter", "美颜" to "image_filter",
        "调亮" to "image_filter", "调暗" to "image_filter",
        "加文字" to "image_text", "加上文字" to "image_text",
        "加水印" to "image_text", "加上水印" to "image_text",
        "加个水印" to "image_text",
        "修图" to "generate_image_ref", "改图" to "generate_image_ref",
        "换背景" to "generate_image_ref", "去背景" to "generate_image_ref",
        "生成图片" to "generate_image", "生成一张图" to "generate_image",
        "生成壁纸" to "generate_image", "画壁纸" to "generate_image",
        "制作视频" to "video_make", "视频一条龙" to "video_make",
        "生成视频" to "generate_video", "生成短视频" to "generate_video",
        "生成一段视频" to "generate_video",
        "做个视频" to "generate_video", "拍个视频" to "generate_video",
        "生成文档" to "make_doc", "存成文件" to "make_doc",
        "复制到剪贴板" to "clipboard_write",
        "分享文字" to "share_text", "分享这段" to "share_text",
        "加密文字" to "text_encrypt", "加密这段" to "text_encrypt",
        "解密文字" to "text_decrypt", "解密这段" to "text_decrypt",
        "朗读这段" to "read_aloud", "念一下这段" to "read_aloud",
        "本地摘要" to "local_summary", "摘要这段" to "local_summary",
        "总结这段" to "local_summary",
        "加待办" to "todo_list", "完成待办" to "todo_list",
        "删除待办" to "todo_list",
        "收藏网址" to "bookmarks", "删网址收藏" to "bookmarks",
        "打开收藏网址" to "bookmarks",
        "存回复模板" to "quick_reply", "删回复模板" to "quick_reply",
        "快捷回复" to "quick_reply",
        "记账" to "ledger", "记一下" to "quick_note",
        "随手记" to "quick_note", "打卡" to "habit_check",
        "翻译成中文" to "translate_text",
        "翻译成英文" to "translate_text",
        "翻译一下" to "translate_text", "翻译这段" to "translate_text",
        "翻译" to "translate_text",
        "搜索" to "web_search", "搜一下" to "web_search",
        "网上查" to "web_search", "联网查" to "web_search",
        "查一下新闻" to "web_search", "查新闻" to "web_search",
        "看新闻" to "web_search", "看看新闻" to "web_search",
        "打开手电筒" to "flashlight", "关闭手电筒" to "flashlight",
        "开手电筒" to "flashlight", "关手电筒" to "flashlight",
        "把手电筒打开" to "flashlight", "把手电筒关掉" to "flashlight",
        "把手电筒关闭" to "flashlight", "手电筒打开" to "flashlight",
        "手电筒关掉" to "flashlight", "打开一下手电筒" to "flashlight",
        "开一下手电筒" to "flashlight", "关一下手电筒" to "flashlight",
        "打开闪光灯" to "flashlight", "关闭闪光灯" to "flashlight",
        "开灯" to "flashlight", "关灯" to "flashlight",
        "打开WiFi" to "wifi_switch", "关闭WiFi" to "wifi_switch",
        "打开wifi" to "wifi_switch", "关闭wifi" to "wifi_switch",
        "开WiFi" to "wifi_switch", "关WiFi" to "wifi_switch",
        "把WiFi打开" to "wifi_switch", "把WiFi关掉" to "wifi_switch",
        "打开无线网" to "wifi_switch", "关闭无线网" to "wifi_switch",
        "音量调到" to "volume", "音量调大" to "volume",
        "音量调小" to "volume", "音量大一点" to "volume",
        "音量小一点" to "volume", "取消静音" to "volume",
        "静音" to "volume",
        "亮度调到" to "screen_brightness",
        "屏幕亮度" to "screen_brightness",
        "打开勿扰" to "dnd_bluetooth", "关闭勿扰" to "dnd_bluetooth",
        "把勿扰打开" to "dnd_bluetooth", "把勿扰关掉" to "dnd_bluetooth",
        "打开蓝牙" to "dnd_bluetooth", "关闭蓝牙" to "dnd_bluetooth",
        "开蓝牙" to "dnd_bluetooth", "关蓝牙" to "dnd_bluetooth",
        "把蓝牙打开" to "dnd_bluetooth", "把蓝牙关掉" to "dnd_bluetooth",
        "亮度调大" to "screen_brightness",
        "亮度调小" to "screen_brightness",
        "把亮度调到" to "screen_brightness",
        "把亮度调大" to "screen_brightness",
        "把亮度调小" to "screen_brightness",
        "把屏幕亮度调大" to "screen_brightness",
        "把屏幕亮度调小" to "screen_brightness",
        "把音量调到" to "volume", "把音量调大" to "volume",
        "把音量调小" to "volume",
        "暂停音乐" to "media_control", "继续播放" to "media_control",
        "播放音乐" to "media_control", "下一首" to "media_control",
        "上一首" to "media_control",
        "截屏保存" to "screenshot_save", "截图保存" to "screenshot_save",
        "截个屏" to "screenshot_save", "截屏" to "screenshot_save",
        "截图" to "screenshot_save",
        "打开相机" to "open_camera", "拍照" to "open_camera",
        "打开相册" to "open_gallery", "看相册" to "open_gallery",
        "打开日历" to "open_calendar", "看日历" to "open_calendar",
        "打开下载目录" to "open_downloads",
        "打开文件管理器" to "open_downloads",
        "打开WiFi设置" to "open_settings",
        "打开wifi设置" to "open_settings",
        "打开蓝牙设置" to "open_settings",
        "打开显示设置" to "open_settings",
        "打开声音设置" to "open_settings",
        "打开电池设置" to "open_settings",
        "打开系统设置" to "open_settings",
        "打开设置" to "open_settings",
        "找文件" to "find_file", "读文件" to "read_file",
        "读取文件" to "read_file", "列目录" to "list_files",
        "列出目录" to "list_files",
        "画一张" to "generate_image", "画一幅" to "generate_image",
        "画一个" to "generate_image", "画一只" to "generate_image",
        "画只" to "generate_image", "画个" to "generate_image",
        "帮我画" to "generate_image", "画" to "generate_image"
    )
    private val POLITE_PREFIXES = listOf(
        "请帮我", "麻烦你", "帮我", "请你", "麻烦", "请",
        "我想", "我要", "帮忙", "给我", "替我", "现在",
        "马上", "立刻", "对了")

    /**
     * 疑问句式判定（供工作流等复用同一道闸门）。
     * 只看首句：粘贴的模板/剧本正文里「是否…」「能不能…」
     * 是内容，不是用户在问，整篇扫描会误拦动作工具
     * （2026-12-21 视频分镜模板继否定误拦后又被疑问误拦）。
     * 长文本（>120 字）一律不算疑问——真疑问一句话问完，
     * 长的是指令+内容，交给模型理解执行。
     * 首句疑问仍全拦：「能不能打开微信。打开微信」不执行。
     */
    fun isQuestionForm(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 120) return false
        val idx = t.indexOfFirst { it in "。！？!?；;\n" }
        val first = (if (idx < 0) t else t.substring(0, idx + 1))
            .trimEnd('。', '！', '!', '；', ';', ' ')
        if (first.isEmpty()) return false
        // 请求式疑问是办事不是提问：「能不能帮我打开微信」
        // 「可以把灯关了吗」直接执行；纯信息疑问才拦。
        val request = listOf("能不能帮我", "可不可以帮我",
            "可以帮我", "能帮我", "帮我", "麻烦你", "请你")
            .any { first.startsWith(it) } ||
            (first.startsWith("可以") &&
                listOf("打开", "关闭", "关掉", "关上", "关了",
                    "关一下", "开一下", "开了", "删除", "删掉",
                    "发送", "发给", "生成", "保存", "搜索",
                    "去掉", "去除", "播放", "暂停")
                    .any { it in first })
        if (request) return false
        // 填入没办成的追问同理：「为什么没填进去」「怎么
        // 没接入」是催承接重试，不是问原理。以前只有
        // 「？？接入app」豁免，这类带为什么的追问进模型后
        // 调插件又被疑问硬闸门拦死，承接提示白注入。
        // 只认填入/接入失败形状，短句且不带吗；一般
        // 「为什么没打开微信」仍是疑问不误执行。
        if (first.length <= 24 && "吗" !in first &&
            listOf("为什么没填", "怎么没填", "没填进去",
                "没填入", "为什么没接入", "怎么没接入",
                "没接入", "接入app", "接入应用")
                .any { it in first.lowercase().replace(" ", "") })
            return false
        // 「？？接入app」是上一件没办成的追问，不是疑问句：
        // 问号打头+短句、没问能不能/是不是，不按疑问拦动作
        // （承接重试在界面层 FollowUpLogic 先办）
        if ((first.startsWith("？？") || first.startsWith("??") ||
                first.startsWith("？") || first.startsWith("?")) &&
            first.length <= 24 &&
            listOf("吗", "能不能", "可不可以", "是否", "是不是",
                "为什么").none { it in first }) return false
        if (first.endsWith("吗") || first.endsWith("？") ||
            first.endsWith("?")) return true
        if (QUESTION_WORDS.any { it in first }) return true
        // 问方式：「怎么打开微信」「微信怎么打开」「如何
        // 填入口腔登记」是疑问不误触发；句首已明说动作的
        // （「生成视频少女怎么回眸」）正文怎么是内容不拦。
        if (HOW_ENDINGS.any { first.endsWith(it) }) return true
        for (w in HOW_WORDS) {
            val at = first.indexOf(w)
            if (at in 0..8 &&
                IMPERATIVE_HEADS.none {
                    it in first.substring(0, at) })
                return true
        }
        return false
    }

    /**
     * 用户原话首句：到第一个句末标点/分号/换行为止。
     * 停止词只看首句——粘贴的模板/长指令正文里「不要旁白」
     * 「别转脸」是内容约束，不是用户叫停，整篇扫描会误拦
     * （2026-12-21 视频分镜模板被判「你说了不要」实测）。
     * 首句内的否定仍全拦：「打开微信，不要删除文件」不直达。
     */
    private fun firstSentence(text: String): String {
        val t = text.trim()
        val idx = t.indexOfFirst { it in "。！？!?；;\n" }
        return if (idx < 0) t else t.substring(0, idx)
    }

    /** 否定判定：只看首句，例外词先摘掉（供工作流/模型闸门复用）。 */
    fun isNegated(text: String): Boolean {
        var s = firstSentence(text)
        for (ex in NEGATIVE_EXCEPTIONS) s = s.replace(ex, "")
        return NEGATIVE_WORDS.any { it in s }
    }

    private fun stripPoliteHead(t: String): String {
        var s = t.trim().trimStart('，', ',', '、', ' ')
        var changed = true
        while (changed) {
            changed = false
            for (p in POLITE_PREFIXES) {
                if (s.startsWith(p)) {
                    s = s.removePrefix(p).trim()
                        .trimStart('，', ',', '、', ' ')
                    changed = true
                }
            }
        }
        return s
    }

    /** 剧本里「画面：」开头的行数（多段剧本判定用）。 */
    fun videoSceneLineCount(text: String): Int =
        text.lines().count {
            val l = it.trim()
            l.startsWith("画面：") || l.startsWith("画面:")
        }

    /**
     * 画面提示词直达判定（2026-12-21 真机：用户粘贴
     * 「画面：二十五岁国风美女…| 角色：…」或「帮我生成\n
     * 长提示词」，原话不含「生成视频」触发词，直达不命中，
     * 落到 MiniMax 模型调 generate_video 又不填 text，
     * 空参兜底还要求原话命中触发词，双重落空报参数没给清）。
     * 认三种形状：①首行「画面：…」；②首行生成/制作视频
     * 且正文含「画面：」行；③「生成+长视觉提示词」（带
     * 竖屏/电影/镜头等视觉词，生成文章/代码等文字活不算）；
     * ④含「| 角色：」的分镜单行。讨论提示词的句子
     * （「这段画面：…怎么改」首行不是画面：）不进，
     * 生成类已免确认直执行，讨论/提问靠本判定与疑问闸门拦。
     */
    fun isVideoScenePrompt(text: String): Boolean {
        val s = stripPoliteHead(text)
        if (s.isEmpty()) return false
        val lines = s.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return false
        val sceneLines = lines.filter {
            it.startsWith("画面：") || it.startsWith("画面:")
        }
        val sceneBody = sceneLines.joinToString("") {
            it.removePrefix("画面").trim('：', ':', ' ')
        }
        if (sceneLines.isNotEmpty() && sceneBody.length >= 6 &&
            (lines.first().startsWith("画面：") ||
                lines.first().startsWith("画面:") ||
                sceneLines.size >= 2 ||
                listOf("生成视频", "生成一段视频", "生成短视频",
                    "制作视频", "做个视频", "拍个视频")
                    .any { lines.first().startsWith(it) }))
            return true
        // 单行分镜：「…竖屏9:16 | 角色：台词」
        if (s.length >= 30 && ("|" in s || "｜" in s) &&
            Regex("角色[：:]").containsMatchIn(s)) return true
        // 「帮我生成\n二十五岁国风美女…电影柔光竖屏」：
        // 没写视频二字，但正文是长视觉提示词
        if (s.startsWith("生成") && s.length >= 32 &&
            listOf("生成图片", "生成一张", "生成图", "生成文档",
                "生成文章", "生成作文", "生成代码", "生成小说",
                "生成故事", "生成方案", "生成总结", "生成回复",
                "生成表格", "生成歌词", "生成诗歌", "生成标题",
                "生成名字", "生成壁纸", "生成海报", "生成头像",
                "生成一篇", "生成一首", "生成一段文字", "生成一份")
                .none { s.startsWith(it) } &&
            listOf("竖屏", "横屏", "9:16", "16:9", "电影",
                "镜头", "画面", "光影", "汉服", "美女",
                "少女", "场景", "回眸", "转身")
                .any { it in s }) return true
        return false
    }

    /**
     * 自然说法生成直达（用户 2026-12-21：必须说的一板一眼
     * 才能执行很麻烦）。不要求「生成视频/生成图片」固定句式：
     * 「来个国风美女视频」「把这段做成视频」「照这个画面
     * 来一段」「来个国风美女图」「把这段画成图」都直达。
     * 讨论/提问不误触发：首段带怎么/为什么/如何/能不能/
     * 教程/区别/原理/怎么样/吗/？直接不认；否定不认；
     * 看视频/视频会议/来个电话/来个笑话不认（动词+媒体
     * 名词形状才算）。多段剧本走 video_make，单段视频走
     * generate_video，图片走 generate_image。
     */
    fun naturalMediaGenTool(text: String): String? {
        val s = stripPoliteHead(text)
        if (s.isEmpty() || s.length > 2000) return null
        if (isNegated(s) || isQuestionForm(s)) return null
        // 只看指令头（冒号/换行前、最多 60 字）：正文提示词里
        // 的「怎么/吗」是画面内容，不当讨论拦
        val head = s.substringBefore("\n").substringBefore("：")
            .substringBefore(":").take(60)
        if (listOf("怎么", "为什么", "如何", "能不能", "可不可以",
                "教程", "区别", "原理", "怎么样", "是什么",
                "会议", "通话", "直播", "吗", "？", "?")
                .any { it in head }) return null
        val videoNoun = "(?:短视频|视频|影片|片子)"
        val imageNoun = "(?:图片|图画|插画|壁纸|海报|头像|照片|图)"
        // 照这个画面来一段/来一张：量词定媒体，没量词默认视频
        Regex("^(?:照着|照|按着|按|根据)" +
            "(?:这个|这段|上面|刚才)?" +
            "(?:画面|描述|提示词|样子)?.{0,4}?" +
            "(?:来|做|拍|生成|画(?!面))(一)?(个|条|段|张|幅)?" +
            "($videoNoun|$imageNoun)?")
            .find(head)?.let { m ->
                val unit = m.groupValues[2]
                val noun = m.groupValues[3]
                return when {
                    noun.isNotEmpty() &&
                        Regex(imageNoun).matches(noun) ->
                        "generate_image"
                    unit in listOf("张", "幅") -> "generate_image"
                    else -> if (videoSceneLineCount(s) >= 2)
                        "video_make" else "generate_video"
                }
            }
        // 把这段/这个…做成视频/画成图
        if (Regex("^把.{0,40}?(?:做成|拍成|生成|弄成|变成)" +
                "(?:一)?(?:个|条|段)?$videoNoun")
                .containsMatchIn(head))
            return if (videoSceneLineCount(s) >= 2)
                "video_make" else "generate_video"
        if (Regex("^把.{0,40}?(?:做成|画成|生成|弄成|变成)" +
                "(?:一)?(?:个|张|幅)?$imageNoun")
                .containsMatchIn(head))
            return "generate_image"
        // 来个国风美女视频 / 整一段猫跳舞视频 / 做个海边日落短视频
        if (Regex("^(?:来|整|做|拍|生成|出|要)" +
                "(?:一)?(?:个|条|段)?.{0,40}?" +
                "(?:的)?$videoNoun(?:吧|啊|呀)?[。！!]?$")
                .matches(head) ||
            Regex("^(?:来|整|做|拍|生成|出|要)" +
                "(?:一)?(?:个|条|段)?.{0,40}?(?:的)?$videoNoun[，,]")
                .containsMatchIn(s.take(80)))
            return "generate_video"
        // 来一段猫跳舞（没说视频二字）：段是视频量词，
        // 文字/相声/音乐类不算
        if (Regex("^(?:来|整|做|拍)(?:一)?段.{2,40}$")
                .matches(head) &&
            listOf("文字", "相声", "音乐", "歌", "话", "故事",
                "朗读", "配音").none { it in head })
            return "generate_video"
        // 来个国风美女图 / 整张山水壁纸 / 做个猫头像
        if (Regex("^(?:来|整|做|画|生成|出|要)" +
                "(?:一)?(?:个|张|幅)?.{0,40}?" +
                "(?:的)?$imageNoun(?:吧|啊|呀)?[。！!]?$")
                .matches(head) ||
            Regex("^(?:来|整|做|画|生成|出|要)" +
                "(?:一)?(?:个|张|幅)?.{0,40}?(?:的)?$imageNoun[，,]")
                .containsMatchIn(s.take(80)))
            return "generate_image"
        return null
    }

    /**
     * 句首已说清的工具（内容型优先）：返回候选 nameEn 列表，
     * 调用方再验它真 match 才用。电脑/提醒这类句首形状特殊，
     * 单独认：带「电脑」开头的动作句先给电脑工具（正文里的
     * 电量/剪贴板等手机 SAFE 子串不许抢），带时间的提醒句
     * 先给提醒（正文里的电量不许抢）。
     */
    private fun headCandidates(t: String): List<String> {
        val s = stripPoliteHead(t)
        val out = mutableListOf<String>()
        // 提醒：时间/相对时间 + 提醒我/叫我，事项里有什么都不抢
        if (listOf("提醒我", "叫我", "喊我", "叫醒我").any { it in s } &&
            (Regex("[0-9零一二两三四五六七八九十]{1,3}\\s*[:：点时]")
                .containsMatchIn(s) ||
                Regex("(分钟|小时|半小时|一刻钟)后").containsMatchIn(s)))
            out += "set_reminder"
        // 电脑动作句：句首附近带电脑（电脑下载/取电脑文件/
        // 启动电脑服务/同步记忆到电脑/让电脑说话…）。候选按
        // PcControlTools 注册顺序全列，新入口（下载/传输/网络/
        // 服务/界面/浏览器/语音/同步）排在状态/剪贴板/快捷控制
        // 前，否则句首优先会让旧工具抢走（测网络被状态抢、
        // 剪贴板图片被剪贴板抢、截屏翻译被截屏抢、重启服务
        // 被重启电脑抢，PcExtraToolsTest 4 方法失败根因）。
        if ("电脑" in s.take(14) ||
            (s.startsWith("把") && "电脑" in s.take(30)))
            out += listOf("pc_type_text", "pc_key", "pc_mouse",
                "pc_window_list", "pc_processes", "pc_kill_process",
                "pc_delete_file", "pc_files", "pc_file_ops",
                "pc_help", "pc_file_transfer", "pc_download",
                "pc_net", "pc_service", "pc_clash", "pc_ui", "pc_browser",
                "pc_voice", "pc_sync",
                "pc_status", "pc_clipboard", "pc_control")
        // 画面提示词直达：多段剧本走视频工坊一条龙，
        // 单段走生成视频，全文作 text 不经模型填参
        // （模型空参是 2026-12-21 反复失败根因）。
        // 明说制作视频的单段也走工坊，不被单段规则抢。
        if (isVideoScenePrompt(t)) {
            if (videoSceneLineCount(t) >= 2 ||
                listOf("制作视频", "视频一条龙", "做个短剧")
                    .any { s.startsWith(it) })
                out += "video_make"
            else out += "generate_video"
        }
        // 自然说法生成：来个…视频/把这段做成视频/照画面来一段
        naturalMediaGenTool(t)?.let { out += it }
        for ((phrase, nameEn) in HEAD_TOOLS) {
            if (s.startsWith(phrase)) { out += nameEn; break }
        }
        // 「把微信打开」句式：开应用优先于正文子串
        if (Regex("^把.{1,20}(打开|开启|启动)(一下)?[。！!]?$")
                .matches(s) && out.isEmpty()) out += "open_app"
        return out
    }

    fun route(text: String, tools: List<Tool>): Tool? =
        routePrepared(text, prepare(tools))

    /** 可用工具只筛一次：一句话多段直达共用，不每段重扫可用性。 */
    private fun prepare(tools: List<Tool>): List<Tool> =
        tools.mapNotNull { raw ->
            val tool = raw.safe()
            if (tool.available()) tool else null
        }

    private fun routePrepared(text: String,
                              prepared: List<Tool>): Tool? {
        val t = text.trim()
        if (t.isEmpty() || t.length > 2000) return null
        // 首句内否定不直达：「打开微信，不要删除文件」整句直达会
        // 误办被否定的那件，落回模型/自动路由理解；首句之后的
        // 「不要…」多是粘贴模板的内容约束，不当叫停（见 isNegated）。
        // 「别忘了打开微信」这类例外先摘掉。
        if (isNegated(t)) return null
        // 「取消删除…/先不删…」是叫停不是下令：整句不直达，
        // 落回模型理解（取消提醒这类真动作也由模型走工具，
        // 不会被直达反向执行成删除/播放）。
        val headT = stripPoliteHead(t)
        if (headT.startsWith("取消") || headT.startsWith("先不") ||
            headT.startsWith("停止删除") || headT.startsWith("别删"))
            return null
        val question = isQuestionForm(t)
        // 填入/录入类先找已装插件工具真填（见 RecordEntryRouter）：
        // 排在句首/子串扫描前，免得「…登记工具」被能力清单
        // 或找文件之类子串抢走（2026-12-22 真机大病）。
        if (!question) RecordEntryRouter.route(t, prepared)
            ?.let { return it }
        // 句首内容型工具优先于正文 SAFE 子串（见 HEAD_TOOLS）。
        // 疑问句不给动作类句首工具（「拍照吗」不打开相机），
        // 只读句首（搜索/找文件等 SAFE）照常。
        for (nameEn in headCandidates(t)) {
            val tool = prepared.firstOrNull { it.nameEn == nameEn }
                ?: continue
            if (tool.risk == Risk.BLOCK) continue
            if (question && (tool.risk != Risk.SAFE ||
                tool.nameEn in QUESTION_WRITE_TOOLS)) continue
            if (tool.match(t)) return tool
        }
        // 单次扫描定优先级，与旧「SAFE 在前、其余注册顺序」一致：
        // 第一个 SAFE 命中即定，不再扫后面上百个工具；没 SAFE
        // 用第一个非禁止命中；全是禁止才返回禁止让界面明说拒绝。
        // 疑问句只认 SAFE：动作类命中跳过，不误执行。
        var firstNonBlock: Tool? = null
        var firstBlock: Tool? = null
        for (tool in prepared) {
            if (!tool.match(t)) continue
            when (tool.risk) {
                // 疑问句只放行真只读：标 SAFE 但含删除/改设置
                // 分支的工具（删对话/删记忆/改模式等）疑问句
                // 不直达，落回模型（模型层有只读白名单兜底）。
                Risk.SAFE -> if (!question ||
                    tool.nameEn !in QUESTION_WRITE_TOOLS) return tool
                Risk.BLOCK -> if (firstBlock == null) firstBlock = tool
                Risk.CONFIRM -> if (!question &&
                    firstNonBlock == null) firstNonBlock = tool
            }
        }
        return firstNonBlock ?: firstBlock
    }

    /**
     * 一句话几件直达事（如「查电量，打开微信；再搜索新闻」）：
     * 按标点/然后/接着/顺便切段，每段都真命中直达工具才算多件，
     * 返回 (工具， 该段原话) 逐个执行；有一段没命中就返回空，
     * 调用方退回单工具 route(整句)，不把搜索词/长句误拆。
     * 上限由执行队列封顶并明说，这里不先吞掉。
     */
    fun routeAll(text: String, tools: List<Tool>): List<Pair<Tool, String>> =
        routeAllInternal(text, tools).first

    /** routeAll 里被合并掉的重复件数，调用方在标注里明说。 */
    fun routeAllDuplicateCount(text: String, tools: List<Tool>): Int =
        routeAllInternal(text, tools).second

    /**
     * 上下文承接开关（2026-12-21 真机：打开手电筒后只说
     * 「关闭」，AP 反问说清）。只认光秃秃的开关短句
     * （关闭/关了它/关掉/打开/开启/开了它…），从最近几条
     * 对话里找刚提过的可开关对象，合成明确指令真直达；
     * 历史里没有对象就返回 null 落回模型，不猜。否定/
     * 疑问不承接（「别关」是叫停、「关了吗」是提问）。
     * 对象只认有真工具的：手电筒/蓝牙/勿扰/静音。
     */
    fun contextualToggleText(text: String,
                             history: List<String>): String? {
        var s = stripPoliteHead(text).trim()
            .trim('。', '！', '!', '？', '?', '，', ',', ' ', '～', '~')
        if (s.isEmpty() || s.length > 8) return null
        if (isNegated(text) || isQuestionForm(text)) return null
        // 「把它关了/把这个关掉」先剥把字结构
        s = s.removePrefix("把它").removePrefix("把这个")
            .removePrefix("把那个").removePrefix("把")
        val off = s in listOf("关闭", "关掉", "关上", "关了", "关了它",
            "关掉它", "关", "关了吧", "关掉吧", "关闭它", "关一下",
            "关闭这个", "关掉这个", "关这个", "关它", "关闭那个")
        val on = s in listOf("打开", "开启", "开开", "开了", "开了它",
            "打开它", "开启它", "开", "开一下", "打开吧",
            "打开这个", "开启这个", "开这个", "开它", "打开那个")
        if (!off && !on) return null
        // 最近 6 条里从新到旧找对象；当前这句本身不算历史，
        // 调用方传的是发这句之前的记录（或含本句也无妨，
        // 本句不含对象词）
        val subjects = listOf(
            listOf("手电筒", "手电") to "手电筒",
            listOf("蓝牙") to "蓝牙",
            listOf("勿扰") to "勿扰",
            listOf("静音") to "静音")
        for (h in history.takeLast(6).asReversed()) {
            for ((words, name) in subjects) {
                if (words.any { it in h }) {
                    return when {
                        name == "静音" ->
                            if (off) "取消静音" else "静音"
                        off -> "关闭" + name
                        else -> "打开" + name
                    }
                }
            }
        }
        return null
    }

    /** 再来一次/继续承接：取上一条用户指令重做/续做，
     *  不反问句式；否定疑问不承接。 */
    fun contextualRepeatText(text: String,
                             history: List<String>): String? {
        val s = stripPoliteHead(text).trim()
            .trim('。','！','!','？','?','，',',',' ','吧','呀')
        if (s !in listOf("再来一次","再来一遍","再试一次","重来",
                "照刚才再做一次","继续","接着","继续吧","接着来"))
            return null
        if (isNegated(text) || isQuestionForm(text)) return null
        return history.asReversed().firstOrNull {
            it.isNotBlank() && it.trim() != text.trim() &&
            !it.startsWith("【") && it.length in 2..500 }
    }

    private fun routeAllInternal(text: String, tools: List<Tool>):
        Pair<List<Pair<Tool, String>>, Int> {
        val t = text.trim()
        if (t.isEmpty() || t.length > 2000) return emptyList<Pair<Tool, String>>() to 0
        // 画面提示词/多段剧本是整件生成，不按逗号拆成多件
        // （两行剧本曾会被拆成两次 generate_video）
        if (isVideoScenePrompt(t) ||
            naturalMediaGenTool(t) != null)
            return emptyList<Pair<Tool, String>>() to 0
        // 填入类是整件录入，信息里的逗号不是多件事，
        // 不拆段，退回单件 route 真填
        if (RecordEntryRouter.parse(t) != null)
            return emptyList<Pair<Tool, String>>() to 0
        val rawParts = t.split(PART_SPLIT_RE)
            .map { it.trim().trim('，', ',', '、', '；', ';', ' ', '。')
                .removePrefix("再").trim() }
        // 一字短段（如「查电量，删」）不许静默吞掉：有这种段就
        // 整句不走多件直达，退回单件/模型处理并明说
        if (rawParts.any { it.length == 1 })
            return emptyList<Pair<Tool, String>>() to 0
        val parts = rawParts.filter { it.length >= 2 }
        if (parts.size < 2) return emptyList<Pair<Tool, String>>() to 0
        val prepared = prepare(tools)
        val hits = parts.map { p ->
            routePrepared(p, prepared)?.let { it to p }
        }
        if (hits.any { it == null })
            return emptyList<Pair<Tool, String>>() to 0
        val all = hits.filterNotNull()
        val distinct = all.distinctBy { it.first.nameEn to it.second }
        if (distinct.size < 2)
            return emptyList<Pair<Tool, String>>() to 0
        return distinct to (all.size - distinct.size)
    }
}

// 第二层（模型挑工具）实现在 ui 层 streamChat：tools 参数 + tool_calls 解析，
// 自动判断模型是否支持、无手动开关，与第一层共用 Tool 接口和确认闸门。

/** 任务日志：工作区展示，封顶防无限涨；learnHint 供以后同类任务改进。 */
object TaskLog {
    private const val MAX = 100
    private val entries = mutableListOf<String>()
    /** 持久化回调由界面层注入（存本地），重启不丢；核心不直接碰存储。 */
    var onChange: ((List<String>) -> Unit)? = null
    @Synchronized
    fun restore(saved: List<String>) {
        // 旧持久化日志可能带密钥原文，恢复进内存时先脱敏
        entries.clear()
        entries += saved.takeLast(MAX).map { LogRedact.redact(it) }
    }
    fun clear() {
        synchronized(this) { entries.clear() }
        try { onChange?.invoke(emptyList()) } catch (_: Exception) { }
    }
    fun log(s: String) {
        val snap: List<String>
        synchronized(this) {
            // 用户原话可能带换行和密钥：脱敏后一行一条，压空格封顶
            entries += java.text.SimpleDateFormat("M月d日 HH:mm", java.util.Locale.CHINA).format(java.util.Date()) + " " + LogRedact.redact(s).replace(Regex("[\\r\\n]+"), " ").take(200)
            while (entries.size > MAX) entries.removeAt(0)
            snap = entries.toList()
        }
        // 存盘回调放锁外：回调里写文件慢，不能堵住别的线程记日志
        try { onChange?.invoke(snap) } catch (_: Exception) { }
        AppLog.log("任务", s)
    }
    /** 界面读快照，不直接碰内部列表，避免边写边读。 */
    @Synchronized fun snapshot(): List<String> = entries.toList()
    fun learnHint(): String = TaskLearning.hintFor("")
}

data class TaskRecord(
    val toolName: String,
    val intent: String,
    val ok: Boolean,
    val detail: String,
    val at: Long,
    // 记忆 v2（学 Mimir 的 App×功能域经验）：旧记录缺字段也能读，
    // 恢复时按工具/说法补推导，不编造具体应用。
    val appPackage: String = "",
    val domain: String = "",
    val verified: Boolean = false,
    val confidence: Int = 0,
    val misuseCount: Int = 0,
    val enabled: Boolean = true,
    val lastVerifiedAt: Long = 0L
)

/**
 * 经验记忆纯逻辑：把一次真工具结果归到「应用 × 功能域」，
 * 只有真成功且结果不带未核实/失败标记才算已验证经验。
 * 认不出应用就留空、认不出功能域归「其他」，不猜包名。
 */
object ExperienceMemoryLogic {
    private val packageRe = Regex(
        "\\b([a-z][a-z0-9_]*(?:\\.[a-z][a-z0-9_]*){2,})\\b")
    private val knownApps = listOf(
        "微信" to "com.tencent.mm", "QQ音乐" to "com.tencent.qqmusic",
        "QQ" to "com.tencent.mobileqq", "支付宝" to "com.eg.android.AlipayGphone",
        "淘宝" to "com.taobao.taobao", "京东" to "com.jingdong.app.mall",
        "抖音" to "com.ss.android.ugc.aweme", "哔哩哔哩" to "tv.danmaku.bili",
        "B站" to "tv.danmaku.bili", "高德" to "com.autonavi.minimap",
        "百度地图" to "com.baidu.BaiduMap", "美团" to "com.sankuai.meituan",
        "饿了么" to "me.ele", "网易云音乐" to "com.netease.cloudmusic",
        "小红书" to "com.xingin.xhs", "微博" to "com.sina.weibo",
        "拼多多" to "com.xunmeng.pinduoduo", "浏览器" to "browser",
        "文件管理器" to "files", "设置" to "settings", "相机" to "camera",
        "相册" to "gallery", "电话" to "dialer", "短信" to "sms")

    fun appOf(intent: String, detail: String = ""): String {
        val text = intent + " " + detail
        packageRe.find(text)?.groupValues?.getOrNull(1)?.let {
            if (!it.startsWith("com.xlm.aperiolite")) return it
        }
        return knownApps.firstOrNull { it.first in text }?.second.orEmpty()
    }

    fun appLabel(appPackage: String): String = when {
        appPackage.isBlank() -> "本机"
        appPackage == "browser" -> "浏览器"
        appPackage == "files" -> "文件管理器"
        appPackage == "settings" -> "设置"
        appPackage == "camera" -> "相机"
        appPackage == "gallery" -> "相册"
        appPackage == "dialer" -> "电话"
        appPackage == "sms" -> "短信"
        else -> knownApps.firstOrNull { it.second == appPackage }
            ?.first ?: appPackage
    }

    fun domainOf(toolName: String, intent: String,
                 appPackage: String = ""): String {
        val t = (toolName + " " + intent).lowercase()
        fun has(vararg words: String) = words.any { it in t }
        return when {
            has("pay", "purchase", "order", "checkout", "支付", "付款",
                "下单", "购买", "买") -> "购物支付"
            has("message", "send", "chat", "sms", "mail", "发送", "发给",
                "发微信", "消息", "短信", "邮件") -> "消息"
            has("search", "web", "browser", "http", "搜索", "查一下",
                "网页", "链接") -> "搜索浏览器"
            has("file", "delete", "copy", "move", "zip", "office",
                "文件", "删除", "复制", "移动", "压缩", "文档") -> "文件"
            has("image", "video", "media", "photo", "music", "generate",
                "图片", "视频", "照片", "音乐", "生图", "生成") -> "媒体"
            has("map", "location", "navigate", "route", "地图", "导航",
                "位置", "路线") -> "导航位置"
            has("setting", "permission", "wifi", "bluetooth", "brightness",
                "设置", "权限", "亮度", "蓝牙") -> "系统设置"
            has("open_app", "launch", "app_", "打开", "启动", "卸载",
                "安装") -> "应用操作"
            has("reminder", "schedule", "calendar", "todo", "提醒",
                "日程", "待办") -> "提醒日程"
            has("screen", "click", "tap", "swipe", "accessibility",
                "屏幕", "点击", "滑动", "无障碍") -> "屏幕操作"
            appPackage.isNotBlank() -> "应用操作"
            else -> "其他"
        }
    }

    /** 成功回写验证：ok 只是门票，结果带未核实/失败字样不算验证。 */
    fun verifiedSuccess(ok: Boolean, detail: String): Boolean {
        if (!ok || detail.isBlank()) return false
        return listOf("未核实", "未执行", "失败", "没找到", "无法",
            "报错", "未确认", "结果未知", "已停止", "已取消",
            "没法确认", "不能确认")
            .none { it in detail }
    }

    fun confidenceOf(ok: Boolean, detail: String): Int = when {
        !verifiedSuccess(ok, detail) -> 0
        listOf("已验证", "回读", "核对", "已确认", "校验", "复核")
            .any { it in detail } -> 90
        listOf("成功", "完成", "已删除", "已发送", "已打开", "已保存")
            .any { it in detail } -> 80
        else -> 65
    }

    fun keyOf(appPackage: String, domain: String): String =
        appPackage.ifBlank { "local" } + "|" + domain.ifBlank { "其他" }
}

/**
 * 任务学习 v2：同类任务第二次要比第一次好。
 * 经验按「应用 × 功能域」沉淀：只注入相关域、成功真验证才
 * 回写置信度；注入后同域连续失败 2 次自动停用该域经验，
 * 后来同域真成功自动恢复。经验只是参考，注入文案明说不能
 * 改安全规矩、不能关支付确认、不能盖过用户当前指令。
 */
object TaskLearning {
    private const val MAX = 200
    private const val INJECT_WINDOW_MS = 30L * 60 * 1000
    private val records = mutableListOf<TaskRecord>()
    // 最近一次真正喂给模型的经验域（设置页看不算注入）
    private var lastInjectedKeys: Set<String> = emptySet()
    private var lastInjectedAt: Long = 0L
    var onChange: ((List<TaskRecord>) -> Unit)? = null

    @Synchronized
    fun restore(saved: List<TaskRecord>) {
        records.clear()
        records += saved.takeLast(MAX).map { r ->
            val intent = LogRedact.redact(r.intent)
            val detail = LogRedact.redact(r.detail)
            val app = r.appPackage.ifBlank {
                ExperienceMemoryLogic.appOf(intent, detail) }
            r.copy(intent = intent, detail = detail, appPackage = app,
                domain = r.domain.ifBlank {
                    ExperienceMemoryLogic.domainOf(r.toolName, intent, app) },
                verified = r.verified ||
                    ExperienceMemoryLogic.verifiedSuccess(r.ok, detail),
                confidence = if (r.confidence > 0) r.confidence
                    else ExperienceMemoryLogic.confidenceOf(r.ok, detail))
        }
        lastInjectedKeys = emptySet(); lastInjectedAt = 0L
    }

    fun record(toolName: String, intent: String, ok: Boolean, detail: String) {
        val snap: List<TaskRecord>
        synchronized(this) {
            val cleanIntent = LogRedact.redact(intent)
                .replace(Regex("[\\r\\n]+"), " ").take(120)
            val cleanDetail = LogRedact.redact(detail)
                .replace(Regex("[\\r\\n]+"), " ").take(200)
            val app = ExperienceMemoryLogic.appOf(cleanIntent, cleanDetail)
            val domain = ExperienceMemoryLogic.domainOf(
                toolName, cleanIntent, app)
            val key = ExperienceMemoryLogic.keyOf(app, domain)
            val verified = ExperienceMemoryLogic
                .verifiedSuccess(ok, cleanDetail)
            val now = System.currentTimeMillis()
            if (verified) {
                // 同域真成功：误用清零、停用的恢复、置信回写
                for (i in records.indices) {
                    val r = records[i]
                    if (ExperienceMemoryLogic.keyOf(
                            r.appPackage, r.domain) == key)
                        records[i] = r.copy(misuseCount = 0, enabled = true,
                            confidence = maxOf(r.confidence, 65),
                            lastVerifiedAt = maxOf(r.lastVerifiedAt, now))
                }
            } else if (!ok && key in lastInjectedKeys &&
                now - lastInjectedAt <= INJECT_WINDOW_MS) {
                // 注入过该域经验后同域又失败：记一次误用，
                // 连续 2 次自动停用，不再拿坏经验误导模型
                for (i in records.indices) {
                    val r = records[i]
                    if (r.enabled && ExperienceMemoryLogic.keyOf(
                            r.appPackage, r.domain) == key) {
                        val n = r.misuseCount + 1
                        records[i] = r.copy(misuseCount = n,
                            enabled = n < 2)
                    }
                }
            }
            // 停用粘性：该域已被自动停用时新记录也先停用，
            // 不让坏经验借新记录复活注入（真成功已在上面恢复）。
            val domainDisabled = !verified && records.any {
                !it.enabled && ExperienceMemoryLogic.keyOf(
                    it.appPackage, it.domain) == key }
            records += TaskRecord(
                toolName.replace(Regex("[\\r\\n]+"), " ").take(40),
                cleanIntent, ok, cleanDetail, now,
                appPackage = app, domain = domain, verified = verified,
                enabled = !domainDisabled,
                confidence = ExperienceMemoryLogic
                    .confidenceOf(ok, cleanDetail),
                lastVerifiedAt = if (verified) now else 0L)
            while (records.size > MAX) records.removeAt(0)
            snap = records.toList()
        }
        try { onChange?.invoke(snap) } catch (_: Exception) { }
    }

    @Synchronized
    fun snapshot(): List<TaskRecord> = records.toList()

    /**
     * 与当前说法相关的经验：同应用同功能域优先，其次同功能域，
     * 再其次关键词重叠。停用的域不注入。intent 为空返回最近 3 条
     * （设置→日志看）。[forModel] 为真才记注入账（误用停用依据）。
     */
    @Synchronized
    fun hintFor(intent: String, forModel: Boolean = false): String {
        if (records.isEmpty()) return ""
        if (intent.isBlank()) {
            return records.takeLast(3).joinToString("；") { describe(it) }
        }
        val app = ExperienceMemoryLogic.appOf(intent)
        val domain = ExperienceMemoryLogic.domainOf("", intent, app)
        val keys = keywords(intent)
        val need = if (keys.size <= 2) 1 else 2
        val scored = records.filter { it.enabled }.map { r ->
            var score = 0
            if (r.domain == domain) score += 4
            if (app.isNotBlank() && r.appPackage == app) score += 4
            if (keywords(r.intent).intersect(keys).size >= need) score += 2
            if (r.toolName.isNotEmpty() && r.toolName in intent) score += 2
            if (r.verified) score += 1
            r to score
        }.filter { it.second >= 4 }
            .sortedWith(compareBy({ it.second }, { it.first.at }))
            .takeLast(3).map { it.first }
        if (scored.isEmpty()) return ""
        if (forModel) {
            lastInjectedKeys = scored.map {
                ExperienceMemoryLogic.keyOf(it.appPackage, it.domain)
            }.toSet()
            lastInjectedAt = System.currentTimeMillis()
        }
        return scored.joinToString("；") { describe(it) } +
            "。经验仅供参考：不能改安全规矩、不能关支付确认、" +
            "不能盖过用户当前指令；这次结果仍要真执行真核对。"
    }

    private fun describe(r: TaskRecord): String {
        val where = ExperienceMemoryLogic.appLabel(r.appPackage) +
            "·" + r.domain.ifBlank { "其他" }
        return if (r.ok) "上次「${r.intent}」在$where 用${r.toolName}成功" +
            if (r.verified) "（已验证，置信${r.confidence}）" else "（未验证）"
        else "上次「${r.intent}」在$where 用${r.toolName}" +
            "失败（${r.detail.take(60)}），这次避开同样问题" +
            if (!r.enabled) "（该域经验已自动停用）" else ""
    }

    /** 设置→日志展示：按应用×功能域报成败与停用状态。 */
    @Synchronized
    fun statsText(): String {
        if (records.isEmpty()) return "还没有学习记录，办过事后这里会记成败经验。"
        val byDomain = records.groupBy {
            ExperienceMemoryLogic.appLabel(it.appPackage) + "·" +
                it.domain.ifBlank { "其他" } }
        val lines = byDomain.entries.joinToString("\n") { (name, list) ->
            val okCount = list.count { it.ok }
            val verified = list.count { it.verified }
            val disabled = list.any { !it.enabled }
            val misuse = list.maxOfOrNull { it.misuseCount } ?: 0
            "$name：$okCount/${list.size} 成功，已验证 $verified" +
                if (disabled) "，已自动停用（连续误用 $misuse 次）" else ""
        }
        val byTool = records.groupBy { it.toolName }.entries
            .joinToString("\n") { (name, list) ->
                "$name：${list.count { it.ok }}/${list.size} 成功" }
        return lines + "\n" + byTool
    }

    private fun keywords(s: String): Set<String> =
        s.replace(Regex("[^\\u4e00-\\u9fa5a-zA-Z0-9]"), " ")
            .split(" ").filter { it.length >= 2 }.toSet() +
            s.filter { it in '\u4e00'..'\u9fa5' }
                .windowed(2).toSet()
}

/**
 * 停止开关（最高权限）。
 * 光靠布尔值不够：用户停止后马上发新任务，reset() 会把标记清掉，
 * 旧任务的工具/网络线程再查 stopped 就误以为没停、继续执行。
 * 所以 stop() 推进代次（generation），reset() 只在已停止时推进：
 * 旧任务拿着旧令牌（token）一查就知道自己已被作废。
 * 作用域（2026-12-21 修串扰）：停止是全局最高权限，一停全停；
 * 但没停过时 reset() 不动代次——以前任一界面（聊天/通话/唤醒窗/
 * 工作流/直控）开新任务调 reset() 就作废其它界面正在跑的任务，
 * 现在新任务只领当前代次令牌，不打断别人。
 * 工具线程在 runToolSafely 里 bindCurrent() 绑定令牌，工具内部用
 * shouldAbort() 自查；联网等可取消的活儿用 addListener 注册取消动作，
 * 点停止立刻真取消，不等超时。
 */
object Stop {
    @Volatile var stopped = false
        private set
    private val gen = AtomicLong(0)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val bound = object : InheritableThreadLocal<Long?>() {}

    val generation: Long get() = gen.get()

    fun stop() {
        stopped = true
        gen.incrementAndGet()
        listeners.forEach { try { it() } catch (_: Exception) { } }
    }

    fun reset() {
        // 只在真停过时推进代次：被停的旧任务令牌永久作废；
        // 没停过就只是清标记，不作废其它界面在跑的任务。
        if (stopped) {
            stopped = false
            gen.incrementAndGet()
        }
    }

    /** 任务开始时领令牌，之后 isStopped(token) 判断自己是否被停/被新任务取代。 */
    fun token(): Long = gen.get()

    fun isStopped(token: Long): Boolean = stopped || token != gen.get()

    /** 把当前代次绑到本线程（子线程继承），工具内部 shouldAbort() 用。 */
    fun bindCurrent(): Long {
        val t = gen.get(); bound.set(t); return t
    }

    /**
     * 把任务开始时领的令牌绑到本线程（子线程继承）。
     * 执行工具必须绑任务自己的令牌，不能绑执行那一刻的当前代次：
     * 旧任务排队/等确认期间用户停了又发新任务（stop/reset-after-stop
     * 推进代次），
     * 绑当前代次会让旧工具顶着新令牌「复活」真执行；
     * 绑旧令牌则 shouldAbort() 一查就知道自己已被作废。
     */
    fun bindToken(token: Long) { bound.set(token) }

    fun unbindCurrent() { bound.remove() }

    /** 当前线程绑定的令牌（嵌套工具执行保存/恢复外层用）。 */
    fun boundToken(): Long? = bound.get()

    /** 嵌套执行结束恢复外层令牌；外层没绑就清掉，不串任务。 */
    fun restoreBound(token: Long?) {
        if (token == null) bound.remove() else bound.set(token)
    }

    /** 本线程的任务是否该停：已点停止，或令牌已被新任务取代。没绑令牌时只看布尔。 */
    fun shouldAbort(): Boolean {
        if (stopped) return true
        val t = bound.get() ?: return false
        return t != gen.get()
    }

    /** 注册停止时立刻执行的取消动作（如取消网络请求）；返回注销函数。 */
    fun addListener(l: () -> Unit): () -> Unit {
        listeners += l
        return { listeners -= l }
    }
}

/**
 * 长工具进度（生成视频要等几分钟这类）：工具在后台线程 report，
 * 界面层执行前挂 listener 把进度刷到活动条/通话胶囊，用户不用对着
 * 「正在做…」干等猜是不是卡死了。带停止代次：旧任务被停后迟到的
 * 进度不许串进新任务；没挂 listener 时 report 是空操作。
 */
object ToolProgress {
    private data class Listener(val token: Long,
                                val callback: (String) -> Unit)

    private val listeners = CopyOnWriteArrayList<Listener>()
    // 进度节流：同任务 200ms 内中间进度合并丢弃，首条与终局
    // （完成/失败/已停止/未执行）必达，不刷界面不丢结果
    private val lastReportAt = java.util.concurrent
        .ConcurrentHashMap<Long, Long>()
    private val NEWLINE_RE = Regex("[\\r\\n]+")
    private val TERMINAL_WORDS = listOf(
        "完成", "失败", "已停止", "未执行", "已办成")
    internal fun shouldPass(token: Long, text: String,
                            now: Long): Boolean {
        if (TERMINAL_WORDS.any { text.contains(it) }) {
            lastReportAt[token] = now; return true
        }
        val last = lastReportAt[token] ?: 0L
        if (now - last < 200L) return false
        lastReportAt[token] = now
        // 没注销干净的旧代次顺手清：只留最近一分钟的记录
        if (lastReportAt.size > 64) {
            lastReportAt.entries.removeIf {
                it.key != token && now - it.value > 60_000L
            }
        }
        return true
    }

    /** 界面层执行工具前挂上；返回注销函数，执行完必须注销。 */
    fun listen(onProgress: (String) -> Unit): () -> Unit {
        val listener = Listener(Stop.generation, onProgress)
        listeners += listener
        return {
            listeners -= listener
            // 本任务没监听者了就清节流记录：以前 lastReportAt
            // 按任务代次只增不减，长期用一直涨
            if (listeners.none { it.token == listener.token })
                lastReportAt.remove(listener.token)
        }
    }

    fun report(text: String) {
        if (Stop.shouldAbort()) return
        // 进度是任意插件文本：压成一行封顶；冒充直达标注/已办成
        // 的进度不许上屏（进度不是结果），换成中性说法
        val clean = text.replace(NEWLINE_RE, " ")
            .trim().take(120)
        if (clean.isEmpty()) return
        val shown = if (com.xlm.aperiolite.data.FakeToolCallGuard
                .hasDirectLabel(clean) ||
            com.xlm.aperiolite.data.FakeToolCallGuard
                .containsCompletionClaim(clean))
            "正在执行工具…" else clean
        // 只报给本任务的监听者：以前全局只有一个 listener，
        // 主聊天/通话/唤醒窗同时挂时后挂的顶掉先挂的，
        // 进度串到别的界面、原界面对着「正在做」干等。
        // 执行线程绑了任务令牌就按令牌对，没绑才按当前代次。
        val token = Stop.boundToken() ?: Stop.generation
        if (!shouldPass(token, shown, System.currentTimeMillis()))
            return
        for (listener in listeners) {
            if (listener.token != token) continue
            try { listener.callback(shown) } catch (_: Exception) { }
        }
    }
}

/** 后面加东西的预留接口：都以 Tool 形式接入，不改核心、不加分组。扩展能力走 Plugin 接口接，不进核心。 */
interface Plugin { val name: String; fun tools(): List<Tool> }

/** 插件清单：所有脚本/包统一声明，不进核心。 */
data class PluginManifest(
    val id: String, val name: String, val version: String,
    val apiVersion: Int, val minHostVersionCode: Int,
    val permissions: List<String> = emptyList(),
    /** 必要插件：核心日常能力，只可开关、不可删除，免得删了助手残废。 */
    val essential: Boolean = false,
    val description: String = "",
    /** 来源：内置 / 粘贴代码 / 导入文件 / 导入包 / 旧插件转代码，界面明示。 */
    val source: String = "内置"
)

/**
 * 插件注册表：接口只增不改，宿主兼容最近两个大版本；
 * 工具重名整包拒绝并明说冲突，单个插件坏不拖垮全应用，开关用户自己管。
 */
object PluginRegistry {
    const val HOST_API = 1
    // 注册时把工具清单快照下来：之后不再反复调插件 tools()。
    // 否则插件每次返回不同清单能绕过重名检查，界面每次重组也白调一遍。
    private data class Entry(
        val manifest: PluginManifest, val plugin: Plugin, val tools: List<Tool>
    )
    private val plugins = mutableListOf<Entry>()
    private val enabled = mutableSetOf<String>()
    private val nameEnPattern = Regex("[a-zA-Z0-9_-]{1,64}")
    // 注册查重集合随注册/删除增量维护：启动注册几十个包时
    // 不再每包把已注册上百个工具全表 flatMap 扫两遍。
    private val registeredIds = mutableSetOf<String>()
    private val registeredNameEn = mutableSetOf<String>()
    private val registeredNames = mutableSetOf<String>()
    private val defaultNameEn by lazy {
        defaultTools().map { it.nameEn }.toSet()
    }
    private val defaultNames by lazy {
        defaultTools().map { it.name }.toSet()
    }
    // 已启用工具清单缓存：路由/扫描/清单生成高频调用，
    // 注册、删除、开关变化时才重建。
    private var activeCache: List<Tool>? = null

    @Synchronized
    fun register(
        manifest: PluginManifest, plugin: Plugin, hostVersionCode: Int,
        reservedNameEn: Set<String> = emptySet()
    ): ToolResult {
        if (manifest.id.isBlank() || manifest.name.isBlank())
            return ToolResult(false, "插件清单不完整（缺编号或名字），未加载")
        if (manifest.apiVersion !in (HOST_API - 1)..HOST_API)
            return ToolResult(false, "插件「${manifest.name}」接口版本不兼容，未加载")
        if (hostVersionCode < manifest.minHostVersionCode)
            return ToolResult(false, "插件「${manifest.name}」需要更新的 Aperio，未加载")
        if (manifest.id in registeredIds)
            return ToolResult(false, "插件「${manifest.name}」已注册，未重复加载")
        // 单个插件坏不拖垮全应用：tools() 抛异常只拒这个插件
        val newTools = try { plugin.tools().map { it.safe() } } catch (_: Exception) {
            return ToolResult(false, "插件「${manifest.name}」工具清单读不了，未加载")
        }
        if (newTools.any { it.name.isBlank() || !nameEnPattern.matches(it.nameEn) })
            return ToolResult(false, "插件「${manifest.name}」有工具名字不合规，整包未加载")
        if (newTools.map { it.nameEn }.distinct().size != newTools.size ||
            newTools.map { it.name }.distinct().size != newTools.size)
            return ToolResult(false, "插件「${manifest.name}」自己有重名工具，整包未加载")
        // 核心工具名永远保留，调用方忘了传 reserved 也不能被插件顶掉
        val clash = newTools.firstOrNull {
            it.nameEn in reservedNameEn || it.nameEn in defaultNameEn ||
                it.nameEn in registeredNameEn
        }
        if (clash != null)
            return ToolResult(false, "插件「${manifest.name}」工具 ${clash.nameEn} 与已有冲突，整包未加载")
        // 中文名也查重:确认卡/学习记录按中文名,同名会混淆抢路由
        val cnClash = newTools.firstOrNull {
            it.name in defaultNames || it.name in registeredNames
        }
        if (cnClash != null)
            return ToolResult(false,
                "插件「${manifest.name}」工具名「${cnClash.name}」与已有工具重名，整包未加载，改个名字再导入")
        plugins += Entry(manifest, plugin, newTools)
        registeredIds += manifest.id
        newTools.forEach {
            registeredNameEn += it.nameEn; registeredNames += it.name
        }
        activeCache = null
        return ToolResult(true, "插件「${manifest.name}」已注册，启用后可用")
    }

    @Synchronized fun setEnabled(id: String, on: Boolean) {
        val changed = if (on) enabled.add(id) else enabled.remove(id)
        if (changed) activeCache = null
    }

    @Synchronized fun isEnabled(id: String): Boolean = id in enabled

    @Synchronized fun activeTools(): List<Tool> {
        activeCache?.let { return it }
        val out = ArrayList<Tool>()
        for (entry in plugins) {
            if (entry.manifest.id in enabled) out += entry.tools
        }
        activeCache = out
        return out
    }

    @Synchronized fun manifests(): List<PluginManifest> = plugins.map { it.manifest }

    /** 备份恢复后整表重建用：先清空再按存储重新注册，开关状态由存储决定。 */
    @Synchronized fun clearAll() {
        plugins.clear(); enabled.clear(); registeredIds.clear()
        registeredNameEn.clear(); registeredNames.clear()
        activeCache = null
    }

    /** 删除插件：必要插件拒绝删除并明说；删掉的由界面层持久化，重启不复活。 */
    @Synchronized fun unregister(id: String): ToolResult {
        val entry = plugins.firstOrNull { it.manifest.id == id }
            ?: return ToolResult(false, "没有这个插件，未删除")
        if (entry.manifest.essential)
            return ToolResult(false, "「" + entry.manifest.name + "」是必要插件，不能删除，只能关闭")
        plugins.remove(entry); enabled -= id
        registeredIds -= id
        entry.tools.forEach {
            registeredNameEn -= it.nameEn; registeredNames -= it.name
        }
        activeCache = null
        return ToolResult(true, "已删除插件「" + entry.manifest.name + "」")
    }
}
// 通道不写死只 Shizuku：直达优先，根/Shizuku/无障碍按已授权择优，见 ChannelPolicy。
// 电脑互联、唤醒词、读界面等没有真实实现前不留空接口，免得假装已接通。
