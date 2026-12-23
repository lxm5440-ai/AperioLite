package com.xlm.aperiolite.core

import android.content.Context
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.safe

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexRecordEntry1 by lazy { Regex("\\s+") }
private val cachedRegexRecordEntry2 by lazy { Regex("\\d") }

// 2026-12-23 重架构第一步：自 Core.kt 机械搬移（同包，行为不变）。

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
            .replace(cachedRegexRecordEntry1, "")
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
            cachedRegexRecordEntry2.containsMatchIn(p.content)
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
        val r = delegate.safe().run(ctx, parsed.content)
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
