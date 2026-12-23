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
import java.util.concurrent.locks.ReentrantLock

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexTools1 by lazy { Regex(""""submit"\s*:\s*true""") }
private val cachedRegexTools2 by lazy { Regex("\\s+") }
private val cachedRegexTools3 by lazy { Regex("[0-9一二三四五六七八九十]+\\s*(点|:)") }
private val cachedRegexTools4 by lazy { Regex("([A-Za-z][A-Za-z0-9_.]*)/[A-Za-z0-9_.\$]+") }
private val cachedRegexTools5 by lazy { Regex("^把(.{1,20}?)(打开|开启|启动)(一下)?$") }
private val cachedRegexTools7 by lazy { Regex("""(\d{1,2}|[零一二两三四五六七八九十]{1,3})\s*[:：点时]\s*(半|\d{1,2}|[零一二两三四五六七八九十]{1,3})?\s*分?""") }
private val cachedRegexTools8 by lazy { Regex(
        "([0-9]{1,4}|[零一二两三四五六七八九十百]{1,4})\\s*" +
            "(分钟|分|小时|钟头|天)后") }
private val cachedRegexTools9 by lazy { Regex("每(?:周|星期|礼拜)([日天一二三四五六])") }
private val cachedRegexTools10 by lazy { Regex("每(?:周|星期|礼拜)[日天一二三四五六]") }
private val cachedRegexTools11 by lazy { Regex(
        "(半个?小时|一刻钟|[0-9零一二两三四五六七八九十百]+\\s*" +
            "(?:分钟|分|小时|钟头|天))后") }
private val cachedRegexTools12 by lazy { Regex(
        "[0-9零一二三四五六七八九十百两]+\\s*(?:点|时)(?:\\s*[0-9零一二三四五六七八九十]+\\s*分?|\\s*半)?") }
private val cachedRegexTools13 by lazy { Regex("[0-9]{1,2}[:：][0-9]{2}") }
private val cachedRegexTools14 by lazy { Regex("[\\s，。、；：:！!？?「」\"']+") }
private val cachedRegexTools15 by lazy { Regex("^(?:点击|点一下|点)(.{1,30})$") }
private val cachedRegexTools16 by lazy { Regex("bounds=\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\"") }
private val cachedRegexTools17 by lazy { Regex("<node\\b[^>]*>") }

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
    // 强制声明（ToolGuard）：每个工具必须显式写 risk，不给默认值。
    // 以前默认 CONFIRM，新工具忘了声明也能注册、风险分级全靠名字猜；
    // 现在漏写编译不过，声明与实际行为对不上在审查时一眼可见。
    val risk: Risk
    fun available(): Boolean = true
    fun match(text: String): Boolean
    fun describe(text: String): String
    fun run(ctx: Context, text: String): ToolResult

    /**
     * 强类型执行入口（技术点 3）：默认把旧文本结果
     * 升为强类型四态，存量工具零改动、行为不变；
     * 新工具覆写它直接吃 [ToolCallRequest.args]
     * 强类型参数、返回带错误码/结构化数据的结果，
     * 不再各自从文本里猜字段。执行层统一从这里进，
     * 闸门/串行锁/幂等/熔断对两条路完全一致。
     */
    fun runTyped(ctx: Context, call: ToolCallRequest): ToolOutcome =
        ToolOutcome.fromLegacy(run(ctx, call.legacyText), name)

    /** 本工具参数规格（从 paramsSchema 派生、带缓存）：
     *  强类型校验与归一共用同一份，不另维护参数表。 */
    fun typedArgSpecs(): List<com.xlm.aperiolite.core.ArgSpec> =
        argSpecsOf(this)
}

/**
 * 工具安全包装：插件工具任何一处抛异常（名字/风险/匹配/说明/执行）
 * 都只影响它自己，不拖闪退、不拖垮整次聊天。
 * 直达路由、模型调用、插件注册返回的都是包装后的工具。
 */
class SafeTool(private val delegate: Tool) : Tool {
    // 工具元数据在注册后不变。缓存一次，避免直达扫描、能力扫描、
    // 模型清单生成时对上百个工具反复调用插件 getter；可用性、
    // 匹配、说明和执行仍每次真查，不缓存动态状态。
    override val name: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        try { delegate.name.ifBlank { "未知工具" } }
        catch (apErr: Throwable) { AppLog.swallowed("Tools", apErr); "未知工具" }
    }
    override val nameEn: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        try { delegate.nameEn } catch (apErr: Throwable) { AppLog.swallowed("Tools", apErr); "" }
    }
    override val description: String by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            try { delegate.description } catch (apErr: Throwable) { AppLog.swallowed("Tools", apErr); "" }
        }
    override val paramsSchema: String by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            try { delegate.paramsSchema } catch (apErr: Throwable) { AppLog.swallowed("Tools", apErr); "{}" }
        }
    override val risk: Risk by lazy(LazyThreadSafetyMode.PUBLICATION) {
        try { delegate.risk } catch (apErr: Throwable) {
            AppLog.swallowed("Tools", apErr); Risk.CONFIRM }
    }
    override fun available(): Boolean =
        try { delegate.available() } catch (apErr: Throwable) {
            AppLog.swallowed("Tools", apErr); false }
    override fun match(text: String): Boolean =
        try { delegate.match(text) } catch (apErr: Throwable) {
            AppLog.swallowed("Tools", apErr); false }
    override fun describe(text: String): String =
        try { delegate.describe(text).ifBlank { "执行「$name」" } }
        catch (apErr: Throwable) { AppLog.swallowed("Tools", apErr); "执行「$name」" }
    override fun run(ctx: Context, text: String): ToolResult =
        try { delegate.run(ctx, text) }
        catch (e: OutOfMemoryError) { throw e }
        catch (apErr: Throwable) { AppLog.swallowed("Tools", apErr)
            ToolResult(false, "「$name」执行失败，未完成，稍后再试") }
    override fun runTyped(ctx: Context,
                          call: ToolCallRequest): ToolOutcome =
        try { delegate.runTyped(ctx, call) }
        catch (e: OutOfMemoryError) { throw e }
        catch (apErr: Throwable) { AppLog.swallowed("Tools", apErr)
            ToolOutcome.Failure(
                "「$name」执行失败，未完成，稍后再试")
        }
    override fun typedArgSpecs():
            List<com.xlm.aperiolite.core.ArgSpec> =
        try { delegate.typedArgSpecs() }
        catch (apErr: Throwable) {
            AppLog.swallowed("Tools", apErr); emptyList() }
}

fun Tool.safe(): Tool = if (this is SafeTool) this else SafeTool(this)

/**
 * 执行闸门判定（界面层接线用，用户 2026-12-16 定）：
 * 除支付/购买类要先确认，其他一律直接执行——危险操作
 * （删文件、终端/root/Shizuku 命令、关机重启、代码插件等）
 * 也不再弹确认，语音说完就办，不用手点。
 * 生成图片/视频/制作视频/参考图生图/口型对齐也不确认、
 * 直接执行（用户 2026-12-21 定：不要这样子确认，可能扣
 * 额度也照办）；只保留真付款/购买（浏览器/电脑/MCP 参数
 * 碰付款下单关键词）确认。
 * 禁止级（毁系统命令等）仍直接拒绝，那不是确认、是不做。
 * 执行层 runToolSafely 还会再复查一遍禁止/可用/停止。
 */
enum class GateDecision { RUN_DIRECT, NEED_CONFIRM, REFUSED }


/**
 * 付款类关键词：浏览器/电脑操作一旦碰到付款、支付、下单、
 * 结账这类字样就走确认，不许模型/直达一句话直接点下去。
 * 已带确认标记（队列确认后追加，或用户原话写了「确认付款」）
 * 不再重复确认。标记在工具解析前会被剥掉，不污染参数。
 */
const val PAYMENT_CONFIRMED_MARKER = "[已确认付款]"
private val PAYMENT_KEYWORDS = listOf(
    "付款", "支付", "购买", "下单", "结账", "结算",
    "确认订单", "提交订单", "立即购买", "充值", "转账", "红包", "订阅", "续费", "去支付", "确认支付",
    "确认付款", "pay now", "checkout", "place order",
    "buy now", "confirm payment")
// mcp_：MCP 工具（HTTP/本地 stdio）是外部服务，调用参数碰到
// 付款类关键词同样先确认，不许模型一句话直接下单
private val PAYMENT_GATED_PREFIXES = listOf("browser_", "pc_", "mcp_")
// 应用内点击/命令也能点到付款终点（屏幕点「确认付款」、
// 终端跑下单命令），原先不在闸门内，模型一句话就能点下去；
// 这类只认付款终点短语，不认普通提及
private val PAYMENT_FINAL_TOOLS = setOf(
    "screen", "ui_operate", "screen_elements", "terminal",
    "terminal_session", "root_cmd", "shizuku_cmd", "linux_env")
private val PAYMENT_FINAL_PHRASES = listOf(
    "确认付款", "确认支付", "去支付", "立即购买", "提交订单",
    "确认订单", "点击付款", "点击支付", "点付款", "点支付",
    "下单购买", "发红包", "pay now", "checkout",
    "place order", "buy now", "confirm payment")
// 只查/只看付款相关信息不是付款终点，不弹确认：
// 「查订阅价格」「付款记录」「点击支付方式」直接办
private val PAYMENT_QUERY_WORDS = listOf(
    "记录", "价格", "规则", "方式", "状态", "查询", "查看",
    "搜索", "查一下", "多少钱", "历史", "明细", "取消订阅",
    "退订", "账单", "余额")

fun paymentConfirmNeeded(tool: Tool, arg: String): Boolean =
    paymentConfirmNeeded(tool.safe().nameEn, arg)

fun paymentConfirmNeeded(nameEn: String, arg: String): Boolean {
    // 生成类（generate_image/video、video_make、参考图生图、
    // 口型对齐）直接执行不确认，用户 2026-12-21 定。
    val prefixGated = PAYMENT_GATED_PREFIXES.any {
        nameEn.startsWith(it) }
    if (!prefixGated && nameEn !in PAYMENT_FINAL_TOOLS)
        return false
    if (PAYMENT_CONFIRMED_MARKER in arg ||
        "（确认付款）" in arg || "(确认付款)" in arg) return false
    val lower = arg.lowercase()
    // 强终点（确认付款/提交订单…）无条件确认；弱终点
    // （点击支付）碰到查询词是看信息不是付款：
    // 「点击支付方式」「点击购买记录」不弹
    val strongFinal = listOf("确认付款", "确认支付", "去支付",
        "立即购买", "提交订单", "确认订单", "发红包",
        "pay now", "checkout", "place order", "buy now",
        "confirm payment")
    if (strongFinal.any { it in lower }) return true
    if (PAYMENT_QUERY_WORDS.any { it in lower }) return false
    if (PAYMENT_FINAL_PHRASES.any { it in lower }) return true
    if (!prefixGated) return false
    if (PAYMENT_KEYWORDS.any { it in lower }) return true
    // 浏览器填表提交只在碰到银行卡类字段时确认：普通表单
    // （搜索/登录/评论）提交是用户自己的发送，直接办；
    // 外部内容触发的发送由 ExternalTaint 另行确认
    if (nameEn in listOf("browser_fill", "browser_steps") &&
        cachedRegexTools1.containsMatchIn(lower) &&
        listOf("银行卡", "信用卡", "cardnumber", "card_number",
            "cvv", "cvc").any { it in lower })
        return true
    return false
}

/** 带参数版：只有浏览器/电脑/MCP 真付款关键词才确认。 */
fun needsPaymentConfirm(tool: Tool, arg: String): Boolean =
    paymentConfirmNeeded(tool, arg)

fun gateDecision(tool: Tool): GateDecision =
    gateDecision(tool, "")

/** 带参数版闸门：队列/工作流用这个，付款关键词不漏。 */
fun gateDecision(tool: Tool, arg: String): GateDecision =
    gateDecisionWithReason(tool, arg).first

/**
 * 执行闸门统一走 ModelFirstGate 三例外（用户定死）：
 * 毁系统拒绝 > 付款最后一下确认 > 外部内容触发的
 * 发送/删除确认，其余一律直达不设门槛。事实由这里按
 * 真判定组装（Risk.BLOCK / paymentConfirmNeeded /
 * ExternalTaint），裁决只在 ModelFirstGate 一处，
 * 不再各路径各写一套 if。返回 (判定, 确认原因)，
 * 原因 "payment"/"injection" 给界面文案分开说。
 * [userText]/[tainted] 只队列路径传（模型调用才有注入
 * 判定）；直达是用户原话本人指令，不传=不进注入确认。
 */
fun gateDecisionWithReason(tool: Tool, arg: String,
                           userText: String = "",
                           tainted: Boolean = false):
        Pair<GateDecision, String> {
    val t = tool.safe()
    val gate = com.xlm.aperiolite.core.ModelFirstGate.gate(
        isPaymentFinalStep = paymentConfirmNeeded(t, arg),
        destroysSystem = t.risk == Risk.BLOCK,
        fromExternalContent = tainted,
        isSendOrDelete = ExternalTaint.isSendOrDelete(
            t.nameEn, arg) &&
            !ExternalTaint.userAskedSendOrDelete(userText))
    return when (gate) {
        com.xlm.aperiolite.core.FinalGate.DESTROY_SYSTEM ->
            GateDecision.REFUSED to ""
        com.xlm.aperiolite.core.FinalGate.PAYMENT_FINAL_CLICK ->
            GateDecision.NEED_CONFIRM to "payment"
        com.xlm.aperiolite.core.FinalGate
            .EXTERNAL_SEND_OR_DELETE ->
            GateDecision.NEED_CONFIRM to "injection"
        com.xlm.aperiolite.core.FinalGate.NONE ->
            GateDecision.RUN_DIRECT to ""
    }
}

/** 剥掉付款确认标记，工具解析参数前调用。 */
fun stripPaymentMarker(text: String): String = text
    .replace(PAYMENT_CONFIRMED_MARKER, "")
    .replace("（确认付款）", "").replace("(确认付款)", "")
    .trim()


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
        is String -> if (v.trim() in listOf("null","{}","[]")) "" else v
        is JSONObject, is JSONArray -> v.toString()
        // 模型偶尔把本该是字符串的参数给成数字/布尔（如 text:123），
        // 转成文字继续办，不丢掉后退回整段坏 JSON
        is Number, is Boolean -> v.toString()
        else -> ""
    }
}

/** 一个 tool_calls 元素 → (工具名, 参数JSON)。兼容 function 包裹和直给 name/arguments 两种形状。 */
fun JSONObject?.toolCallParts(): Pair<String, String> {
    if (this == null) return "" to ""
    val fn = optJSONObject("function") ?: this
    // 个别接口把参数放在 input/parameters 里而不是 arguments
    val args = listOf("arguments", "input", "parameters")
        .firstNotNullOfOrNull {
            fn.cleanToolString(it).takeIf { v -> v.isNotBlank() }
        }.orEmpty()
    return fn.cleanToolString("name").trim() to args
}

private val TOOL_NAME_EN_RE = Regex("[a-zA-Z0-9_-]{1,64}")
private val CAPABILITY_STRIP_RE =
    Regex("[\\s，。！？!?、：:；;／/＋+]")
private val CAPABILITY_REQUEST_RE = Regex(
    "^(你|请|帮我|麻烦|给我)?" +
        "(检查|查看|查一下|查|看一下|看看|看|列出|列一下|列|" +
        "盘点|清点|统计|告诉我|显示|展示)?" +
        "(下|一下)?(你|你的|现在|当前|本机|手机里|应用里|AP2|aperio)?" +
        "(现在|当前)?(有|可用|能用|能|已启用|启用了|装了|安装了)?" +
        "(所有|全部|全都|每个|各)?(的)?(什么|哪些)?" +
        "(工具插件|插件工具|工具和插件|插件和工具|工具|插件|功能|能力|本事)" +
        "(清单|列表|情况|状态)?" +
        "(有哪些|有什么|有多少|都有什么|都有哪些|都有些什么)?$|" +
        "^(把)?(所有|全部|全都)?(的)?" +
        "(工具插件|插件工具|工具和插件|插件和工具|工具|插件|功能|能力)" +
        "(都)?(列出来|列一下|列出|报一下|说一下)$")
private val CAMEL_BOUNDARY_RE = Regex("([a-z0-9])([A-Z])")
private val TOOL_NAME_SEPARATOR_RE = Regex("[\\s\\-]+")
private val TOOL_NAME_UNDERSCORE_RE = Regex("_+")
private val TOOL_ARG_NEWLINE_RE = Regex("[\\r\\n]+")

/**
 * 参数 schema 解析缓存：同一批上百个工具每轮聊天、每次重试、
 * 每次自动选工具都要生成清单，重复 JSONObject 解析纯浪费。
 * 只缓存解析成功的不可变用法（调用方只读/序列化）；缓存封顶，
 * 插件频繁增删也不会无限涨。坏 schema 不缓存，修好后下轮能进。
 */
private val toolSchemaCache = ConcurrentHashMap<String, JSONObject>()

private fun parsedToolSchema(raw: String): JSONObject? {
    toolSchemaCache[raw]?.let { return it }
    val parsed = try { JSONObject(raw) } catch (apErr: Exception) { AppLog.swallowed("Tools", apErr); return null }
    if (toolSchemaCache.size >= 256) toolSchemaCache.clear()
    return toolSchemaCache.putIfAbsent(raw, parsed) ?: parsed
}

private fun stripSchemaDescriptions(obj: JSONObject): JSONObject {
    val out = JSONObject()
    val keys = obj.keys()
    while (keys.hasNext()) {
        val k = keys.next()
        if (k == "description") continue
        out.put(k, when (val v = obj.opt(k)) {
            is JSONObject -> stripSchemaDescriptions(v)
            is JSONArray -> JSONArray().also { arr ->
                for (i in 0 until v.length()) {
                    val item = v.opt(i)
                    arr.put(if (item is JSONObject)
                        stripSchemaDescriptions(item) else item)
                }
            }
            else -> v
        })
    }
    return out
}

/**
 * 给模型看的工具清单（OpenAI 兼容 tools 格式）。
 * [compact] 给选工具小模型：说明截短、参数只留形状，直接生成，
 * 不再先建完整清单再递归删说明。两种形状共用同一套过滤：
 * 禁止级不进清单、不可用不进、重名只留第一个、坏 schema 只跳过它。
 * 近义工具同场时两种形状都注入【消歧】边界（主模型全量
 * 清单不截断原说明、只追加；compact 封顶 280）——以前
 * 只有选工具小模型路注入，主模型自己选工具时反而没有，
 * 近义工具间乱选。原生 Anthropic/Gemini 通道由这份清单
 * 转换，消歧一并带过去。
 */
fun toolsJson(tools: List<Tool>, compact: Boolean = false): JSONArray {
    val arr = JSONArray()
    val seen = HashSet<String>(tools.size * 2)
    for (raw in tools) {
        val t = raw.safe()
        // 能力清单不给模型看（ModelShortlist.LOCAL_ONLY_TOOLS）：
        // 只走本地直达精简摘要，
        // 不许模型自由调出整屏清单
        if (t.risk == Risk.BLOCK || !TOOL_NAME_EN_RE.matches(t.nameEn) ||
            t.nameEn in com.xlm.aperiolite.core.ModelShortlist
                .LOCAL_ONLY_TOOLS ||
            !t.available() || !seen.add(t.nameEn)) continue
        val schema = parsedToolSchema(t.paramsSchema) ?: continue
        arr.put(JSONObject().put("type", "function").put(
            "function", JSONObject()
                .put("name", t.nameEn)
                .put("description",
                    if (compact) t.description.take(140) else t.description)
                .put("parameters",
                    if (compact) stripSchemaDescriptions(schema) else schema)))
    }
    com.xlm.aperiolite.core.AutoToolRouter
        .applyDisambiguation(arr,
            descCap = if (compact) 280 else null)
    return arr
}

/** 问当前有什么工具/功能：走本机真清单，不让模型乱选别的工具。 */
fun isCapabilityListRequest(text: String): Boolean {
    val s = text.trim().replace(CAPABILITY_STRIP_RE, "")
    if (s.isEmpty() || s.length > 40) return false
    // 否定不是问清单：「不要列出全部工具」含列出工具子串，
    // 以前判 true，靠直达层否定先拦才没误回清单；判定
    // 本身也要对，模型改道/元工具误调判定都用它。
    if (listOf("不要", "别", "不用", "先不", "不想")
            .any { s.startsWith(it) }) return false
    // 任务句带「工具」字眼不是问清单：「<信息>填入口腔
    // 就诊登记工具」是办事，绝不回能力清单（2026-12-22 真机）
    if (listOf("填入", "填到", "录入", "记入", "登记到",
            "登记进", "存入", "添加到", "加到")
            .any { it in s }) return false
    if (listOf("怎么用", "为什么", "教程", "区别", "坏了", "删除", "删掉",
            "安装插件", "更新插件", "关闭插件", "禁用插件", "启用插件",
            "打开插件", "配置插件", "插件怎么", "工具怎么",
            "有哪些问题", "有什么问题", "故障", "报错", "不能用", "没反应")
            .any { it in s }) return false
    if (listOf("有什么工具", "有哪些工具", "什么工具", "工具清单", "工具列表",
            "列出工具", "查看工具", "检查工具", "可用工具", "能用什么工具",
            "检查所有工具", "检查全部工具", "所有工具插件", "全部工具插件",
            "工具插件有哪些", "插件有哪些", "插件有什么", "查看插件",
            "检查插件", "列出插件", "插件清单", "插件列表", "可用插件",
            "你有什么功能", "有什么功能", "有哪些功能", "什么功能",
            "功能清单", "功能列表", "你能做什么", "你能干什么", "能干什么",
            "你有什么本事", "有什么本事", "能力清单", "你会什么", "你会干什么")
            .any { it in s }) return true
    return CAPABILITY_REQUEST_RE.matches(s)
}

private val MULTILINE_TEXT_TOOLS = setOf(
    "make_doc", "write_file", "quick_note", "clipboard_write",
    "office_edit", "pdf_append_page", "text_encrypt", "text_decrypt",
    "text_clean")

/** 模型填参数的字段名五花八门：text 之外 prompt/scene/
 *  description/content 等都认，别把整段 JSON 当指令文本
 *  塞给工具（MiniMax 生视频常填 prompt 或干脆不填）。 */
private val MODEL_ARG_TEXT_KEYS = listOf(
    "text", "prompt", "scene", "description", "query",
    "input", "content", "message", "instruction", "value")

/** 空参兜底认原话的内容型工具：模型已选定工具、只是没填
 *  text 时，用户原话本身就是内容（画面提示词/待译文/搜索词），
 *  全文作 text 继续办。否定/疑问已在前面硬拦；生成类还有
 *  扣费确认闸门，误判先弹确认。删文件/终端这类动作工具
 *  不在此列，空参乱调仍明说未执行。 */
private val EMPTY_ARG_USER_TEXT_TOOLS = setOf(
    "generate_video", "generate_image", "video_make",
    "translate_text", "web_search", "read_aloud",
    "local_summary", "share_text", "ledger", "todo_list",
    "sms_compose", "quick_reply", "word_count",
    "encode_decode", "generate_image_ref", "video_dub",
    "video_lipsync", "video_align", "video_concat",
    "make_doc", "write_file", "quick_note", "clipboard_write",
    "text_clean")

private val TOOL_NAME_ALIASES = mapOf(
    "read_screen" to "screen", "current_screen" to "screen",
    "screen_read" to "screen", "check_screen" to "screen",
    "screenshot" to "screen", "screen_reader" to "screen",
    "get_screen" to "screen", "view_screen" to "screen",
    "list_tools" to "capability_list", "tools" to "capability_list",
    "capabilities" to "capability_list",
    "list_capabilities" to "capability_list",
    "get_capabilities" to "capability_list",
    "capability" to "capability_list",
    "list_functions" to "capability_list",
    "open_application" to "open_app", "launch_app" to "open_app",
    "start_app" to "open_app",
    "operate_app" to "app_operate", "app_operation" to "app_operate",
    "reminder" to "set_reminder", "create_reminder" to "set_reminder",
    "add_reminder" to "set_reminder",
    "search" to "web_search", "websearch" to "web_search",
    "search_web" to "web_search", "google_search" to "web_search",
    "bing_search" to "web_search")

/**
 * 一批模型工具调用共用的工具索引。以前每个调用都要把上百个工具
 * map/safe/线性扫三遍（归一、找工具、判已知），多工具时是
 * 调用数×工具数；现在建一次中文名/英文名/小写英文名索引，
 * 每个调用只查表。重名保留第一个，与旧 firstOrNull 语义一致。
 */
internal class ToolIndex(tools: List<Tool>) {
    val tools: List<Tool> = tools.map { it.safe() }
    private val byName = HashMap<String, Tool>(this.tools.size * 2)
    private val byNameEn = HashMap<String, Tool>(this.tools.size * 2)
    private val byLowerNameEn = HashMap<String, Tool>(this.tools.size * 2)

    init {
        for (tool in this.tools) {
            byName.putIfAbsent(tool.name, tool)
            byNameEn.putIfAbsent(tool.nameEn, tool)
            byLowerNameEn.putIfAbsent(tool.nameEn.lowercase(), tool)
        }
    }

    fun tool(nameEn: String): Tool? = byNameEn[nameEn]

    /**
     * 模型幻觉工具名归一：大小写、连字符/空格、驼峰、functions. 前缀、
     * 中文名、常见近义别名都先对回真工具；对不上仍返回空由上层
     * 明说未执行，不拿相近工具冒充。别名目标不在清单时同样对不上。
     */
    fun normalize(rawNameEn: String): String {
        val raw = rawNameEn.trim().trim('`', '"', '\'', '「', '」')
            .takeUnless { it.equals("null", true) }.orEmpty()
        if (raw.isEmpty()) return ""
        byName[raw]?.let { return it.nameEn }
        val noPrefix = raw.substringAfterLast('.')
            .substringAfterLast(':').substringAfterLast('/')
        val snake = noPrefix
            .replace(CAMEL_BOUNDARY_RE, "$1_$2")
            .replace(TOOL_NAME_SEPARATOR_RE, "_")
            .lowercase().trim('_')
            .replace(TOOL_NAME_UNDERSCORE_RE, "_")
        byLowerNameEn[snake]?.let { return it.nameEn }
        val target = TOOL_NAME_ALIASES[snake] ?: return ""
        return if (byNameEn.containsKey(target)) target else ""
    }
}

fun normalizeModelToolName(tools: List<Tool>, rawNameEn: String): String =
    ToolIndex(tools).normalize(rawNameEn)

/** 模型工具调用转回直达文本，走同一道执行闸门。识别不了返回 null。 */
fun toolFromModelCall(tools: List<Tool>, rawNameEn: String, argsJson: String,
                      userText: String = ""): Pair<Tool, String>? =
    toolFromModelCall(ToolIndex(tools), rawNameEn, argsJson, userText)

/** 详细版：参数硬问题带 RetryOnce 纠错提示（直控回执用，
 *  调用方据此精准改参重试一次，不笼统报参数没给清）。 */
fun parseModelCall(tools: List<Tool>, rawNameEn: String,
                   argsJson: String,
                   userText: String = ""): ModelCallParse =
    parseModelCall(ToolIndex(tools), rawNameEn, argsJson,
        userText)

/**
 * 只读查询类工具：用户用疑问句问（「电量多少」「现在几点」）
 * 模型调这些是正当查询，不拦。其余动作类工具，用户原话是
 * 否定/疑问时硬拦——模型再怎么想调也不执行。
 */
private val READ_ONLY_MODEL_TOOLS = setOf(
    "capability_list", "datetime", "system_status", "web_search",
    "github_query", "read_url", "find_file", "list_files",
    "read_file", "file_info", "workspace_files",
    "recent_notifications",
    "notification_digest", "device_info", "check_app",
    "calculator", "currency_convert", "lunar_date",
    "holiday_countdown", "wifi_info", "bluetooth_devices",
    "app_usage", "net_speed", "word_count", "random_number",
    "random_decide", "life_calc", "date_interval", "file_hash",
    "image_info", "encode_decode", "timestamp_tz", "text_clean",
    "color_convert", "sensor_read", "public_ip", "dns_lookup",
    "pc_status", "pc_window_list", "pc_processes", "pc_files",
    "browser_read", "local_summary", "qr_decode",
    "clipboard_read", "resume_video")

/**
 * 模型调用硬闸门：用户原话是否定（不要/别/不用…，例外词除外）
 * 一律不执行任何工具；是疑问句（能不能/是否/…吗/？）只许
 * 只读查询。返回拦截原因，空 = 放行。队列用它明说未执行原因，
 * 不把否定/疑问误报成「参数没给清」。
 */
fun modelCallBlockReason(userText: String, toolNameEn: String): String {
    val t = userText.trim()
    if (t.isEmpty()) return ""
    // 回话说人话（2026-12-23 真机）：内部判断（否定句/
    // 疑问句分类）永不上屏，只说结果和下一步
    if (com.xlm.aperiolite.core.DirectRouter.isNegated(t))
        return "好，这件不做了"
    if (com.xlm.aperiolite.core.DirectRouter.isQuestionForm(t) &&
        toolNameEn !in READ_ONLY_MODEL_TOOLS)
        return "我先不乱动，你说做我就做"
    return ""
}

/**
 * 模型误调元工具判定（2026-12-22 真机：填入指令被模型
 * 调成能力清单、找文件搜原话、追问「接入app」被查同名
 * 应用）。任务句里模型调清单/查应用/找文件这类排查
 * 工具、参数还是用户原话或追问碎片时，判误调：队列层
 * 拦截并转回原任务直达，不把内部排查当答复上屏。
 * 用户真问功能、真找文件、真查应用不误伤。
 */
fun modelMetaMisuse(nameEn: String, argsJson: String,
                    userText: String): Boolean {
    val u = userText.trim()
    if (u.isEmpty()) return false
    // 工具乱调拦截（2026-12-23 真机：虚拟屏跑烟花代码被
    // 调成写文件空参+当前屏幕）：与原话对不上的调用一律
    // 判误调，队列转回原任务直达，内部排查不上屏
    if (CodePreviewLogic.isIrrelevantCall(nameEn, argsJson, u))
        return true
    return when (nameEn) {
        "capability_list" -> !isCapabilityListRequest(u)
        "find_file", "list_files", "read_file" -> {
            // 参数把用户整句原话当文件名搜，且原话根本
            // 没提文件——是模型在乱排查，不是真找文件
            val core = u.replace(cachedRegexTools2, "")
            core.length >= 8 &&
                listOf("文件", "目录", "文件夹", "找一下",
                    "打开").none { it in u } &&
                argsJson.replace(cachedRegexTools2, "")
                    .contains(core.take(24))
        }
        "check_app" -> {
            // 把追问碎片/动作词当应用名查（「接入app」）
            val a = argsJson.lowercase()
            listOf("接入", "填入", "录入", "登记", "？", "?")
                .any { it in a } &&
                listOf("装没装", "有没有装", "查应用",
                    "检查应用").none { it in u }
        }
        else -> false
    }
}

/**
 * 模型调用解析的详细结果：工具+执行文本之外，带参数
 * 归一/补齐的回显与硬问题。text 空且 tool 非空 =
 * 参数硬问题（枚举圈外/必填类型错/缺必填且原话兜不住），
 * 队列据此走 RetryOnce 精准重试一次/只问用户一个点，
 * 不再笼统报「参数没给清」。tool 空 = 不认识/被硬闸门
 * 拦/元工具误调，与以前 null 同义。
 */
data class ModelCallParse(
    val tool: Tool?,
    val text: String,
    val issues: List<com.xlm.aperiolite.core.ArgIssue> =
        emptyList(),
    /** 代码补/归一了什么（素材来源、默认值、枚举归一），
     *  结果里回显给用户看用了哪一份。 */
    val notes: List<String> = emptyList(),
    /** 同一批参数的强类型版（归一后、伪造确认字段
     *  已剥）：队列带着它进执行层，强类型工具直接
     *  吃字段，不再从文本里猜。旧文本 text 不变。 */
    val typedArgs: ToolArgs = ToolArgs.EMPTY) {
    val argFailed: Boolean get() =
        tool != null && text.isBlank() && issues.isNotEmpty()
    /** 给模型的精准纠错（RetryOnce 第一次）。 */
    val retryHint: String get() = if (!argFailed) "" else
        com.xlm.aperiolite.core.RetryOnce.decide(
            tool!!.nameEn, tool.name, issues,
            alreadyRetried = false)?.modelHint.orEmpty()
    /** 重试后还缺/问用户的话（RetryOnce 第二次口径）。 */
    val askText: String get() = if (!argFailed) "" else
        com.xlm.aperiolite.core.RetryOnce.decide(
            tool!!.nameEn, tool.name, issues,
            alreadyRetried = true)?.userText.orEmpty()
}

// 参数规格派生缓存：schema 不变规格不变，封顶防插件增删涨爆
private val argSpecCache =
    ConcurrentHashMap<String, List<com.xlm.aperiolite.core.ArgSpec>>()

private fun argSpecsOf(tool: Tool):
        List<com.xlm.aperiolite.core.ArgSpec> {
    val schema = tool.paramsSchema
    argSpecCache[schema]?.let { return it }
    val specs = com.xlm.aperiolite.core.ArgNormalize
        .specsFromSchema(schema)
    if (argSpecCache.size >= 256) argSpecCache.clear()
    return argSpecCache.putIfAbsent(schema, specs) ?: specs
}

internal fun toolFromModelCall(index: ToolIndex, rawNameEn: String,
                               argsJson: String,
                               userText: String = ""): Pair<Tool, String>? {
    val parsed = parseModelCall(index, rawNameEn, argsJson,
        userText)
    val tool = parsed.tool ?: return null
    if (parsed.text.isBlank()) return null
    return tool to parsed.text
}

internal fun parseModelCall(index: ToolIndex, rawNameEn: String,
                            argsJson: String,
                            userText: String = ""):
        ModelCallParse {
    fun blocked() = ModelCallParse(null, "")
    // 否定硬闸门先于一切：连能力清单改道也不许（「不要列工具」）
    if (userText.isNotBlank() &&
        com.xlm.aperiolite.core.DirectRouter.isNegated(userText))
        return blocked()
    // 用户明明问工具清单，模型却乱选 screen/幻觉名时改走真清单；
    // 其余幻觉名先归一（大小写/驼峰/前缀/中文名/别名），对不上不执行。
    val nameEn = if (isCapabilityListRequest(userText) &&
        index.tool("capability_list") != null)
        "capability_list" else index.normalize(rawNameEn)
    if (nameEn.isEmpty()) return blocked()
    // 疑问硬闸门：问能不能/是不是/…吗 只许只读查询，动作类不执行
    if (modelCallBlockReason(userText, nameEn).isNotEmpty())
        return blocked()
    // 元工具误调硬拦：任务句调能力清单/拿原话找文件/
    // 拿追问碎片查应用，一律不执行，队列层转回原任务
    if (modelMetaMisuse(nameEn, argsJson, userText))
        return blocked()
    // 说「闹钟」不触发任何东西：模型想转成内部提醒也硬拦，不靠描述软约束
    if (nameEn == "set_reminder" && "闹钟" in userText) return blocked()
    val tool = index.tool(nameEn) ?: return blocked()
    // 模型异常返回超长参数时先限长再解析，不让 JSON 解析和后续
    // 工具文本被几十万字拖住；浏览器多步上限仍是 20000 字。
    val boundedArgs = if (argsJson.length > 65536)
        argsJson.take(65536) else argsJson
    val parsedArgs = try { JSONObject(boundedArgs) } catch (_: Exception) {
        JSONObject()
    }
    // 模型自带付款确认字段剥离（ArgGapFill）：真确认只由
    // 界面点击注入。只剥付款确认类（含变体/嵌套）；外部
    // 浏览器/电脑/MCP 工具严格口径，confirmed/paid 也剥；
    // 普通工具的 confirmed/paid 是业务数据，保留不丢
    val strictConfirm = listOf("browser_", "pc_", "mcp_")
        .any { nameEn.startsWith(it) }
    com.xlm.aperiolite.core.ArgGapFill
        .stripFakeConfirms(parsedArgs, strictConfirm)
    // arguments 双重编码（字符串里套 JSON）解一层，不把整段 JSON
    // 当指令文本塞给工具
    val aRaw = listOf("arguments", "input", "parameters")
        .firstNotNullOfOrNull { key ->
            val inner = parsedArgs.cleanToolString(key).trim()
            if (inner.startsWith("{")) {
                try { JSONObject(inner) } catch (_: Exception) { null }
            } else null
        } ?: parsedArgs
    if (aRaw !== parsedArgs) com.xlm.aperiolite.core.ArgGapFill
        .stripFakeConfirms(aRaw, strictConfirm)
    // 参数补齐+归一（ArgGapFill/ArgNormalize 接执行层）：
    // 缺图片/文件/视频路径用本条附带/最近一份补（素材
    // 登记在 TurnMaterialStore），枚举同义/大小写、数字/
    // 开关字符串、schema 默认值代码归一，不让模型猜；
    // 未声明字段原样保留（模型优先，业务数据不丢）。
    // 数据类工具正文里的付款标记是数据本身，补齐层剥
    // 标记时先存后恢复，不丢数据（与文末 markerIsData
    // 同一口径）。
    val markerIsDataEarly = nameEn.startsWith("script_") ||
        nameEn in listOf("ledger", "quick_note", "make_doc",
            "write_file", "clipboard_write", "share_text",
            "translate_text", "sms_compose", "todo_list")
    val savedDataText = if (!markerIsDataEarly) emptyMap()
        else MODEL_ARG_TEXT_KEYS.filter { aRaw.has(it) }
            .associateWith { aRaw.opt(it) }
    val specs = argSpecsOf(tool)
    val requiredFields = specs.filter { it.required }
        .map { it.field }.toSet()
    val filled = com.xlm.aperiolite.core.ArgGapFill.fill(
        aRaw, requiredFields,
        com.xlm.aperiolite.core.TurnMaterialStore.snapshot(),
        // 不悄塞旧素材：外发/删除/外部类没明说指代不补
        // 最近一份，本地加工类照常补并回显来源
        allowRecentFallback = com.xlm.aperiolite.core
            .ArgGapFill.recentFallbackAllowed(userText, nameEn))
    val normalized = com.xlm.aperiolite.core.ArgNormalize
        .normalize(filled.args, specs)
    val aNorm = normalized.args
    for ((k, v) in savedDataText) aNorm.put(k, v)
    val argNotes = (filled.filledNotes +
        normalized.coercedNotes).distinct()
    fun argFail(issues: List<com.xlm.aperiolite.core.ArgIssue>) =
        ModelCallParse(tool, "", issues, argNotes,
            ToolArgs.fromJSONObject(aNorm))
    // 硬问题：枚举填了圈外值（执行就是办错事）、必填
    // 字段类型错/超范围。缺必填先不硬拦——原话兜底/
    // 内容型/只读默认还能办成，兜不住时文末再报缺参；
    // 可选字段类型错不拦，原文进附加字段工具自己认。
    val hardIssues = normalized.issues.filter { issue ->
        issue.code == "invalid_enum" ||
            (issue.code != "missing" &&
                issue.field in requiredFields)
    }
    if (hardIssues.isNotEmpty()) return argFail(hardIssues)
    val a = aNorm
    fun clean(s: String, max: Int) =
        s.replace(TOOL_ARG_NEWLINE_RE, " ").trim().take(max)
    // 参数对象里只有空的 text 类字段（{"text":""}/{"text":null}）
    // 本质是空参：不把整段 JSON 当指令文本塞给工具，退回
    // 原话兜底；带真结构化字段的插件参数原文直通不受影响
    // 只看模型原参判空参：代码注入的默认值/补的路径
    // 不算模型给了指令，免得 {} 被默认值撑成一段 JSON
    // 当指令文本、原话兜底反而走不了
    val onlyBlankTextKeys = aRaw.length() > 0 &&
        aRaw.keys().asSequence().all { key ->
            (key in MODEL_ARG_TEXT_KEYS ||
                com.xlm.aperiolite.core.ArgGapFill
                    .isFakeConfirmKey(key, strictConfirm)) &&
                aRaw.cleanToolString(key).isBlank()
        }
    // 原文兜底用补齐归一后的版本（路径/枚举已归一），
    // 不让伪造确认标记从兜底路漏回
    val rawArgsFallback = when {
        onlyBlankTextKeys || aRaw.length() == 0 -> ""
        a.length() > 0 -> a.toString()
        else -> boundedArgs
    }
    // text 之外的结构化字段（amount/date/path/recipient…）
    // 原先取了 text 就全丢，模型填得越结构化丢得越多。
    // 插件/MCP/电脑类整包 JSON 交给它自己解析；普通工具
    // 把附加字段拼回文本尾巴，工具按文本解析也能看到
    val extraKeys = a.keys().asSequence().filter { key ->
        key !in MODEL_ARG_TEXT_KEYS &&
            !com.xlm.aperiolite.core.ArgGapFill
                .isFakeConfirmKey(key, strictConfirm) &&
            a.cleanToolString(key).isNotBlank()
    }.toList()
    val extraSuffix = if (extraKeys.isEmpty()) "" else
        "（" + extraKeys.joinToString("；") { key ->
            key + "：" + clean(a.cleanToolString(key), 200)
        } + "）"
    var text = when (nameEn) {
        "open_app" -> {
            val app = listOf("app", "app_name", "name", "text", "input")
                .firstNotNullOfOrNull {
                    clean(a.cleanToolString(it), 30)
                        .replace(Regex(
                            "^(?:在|用)?(?:虚拟屏|预览屏)" +
                                "(?:里|中|上)?(?=打开|开启|启动)"), "")
                        .removePrefix("打开").trim()
                        .takeIf { v -> v.isNotEmpty() }
                }.orEmpty()
            val fromUser = clean(userText, 30)
                .removePrefix("请帮我").removePrefix("帮我")
                .removePrefix("打开").removePrefix("启动")
                .removePrefix("进入").trim()
            val target = app.ifEmpty { fromUser }
            if (target.isEmpty()) return argFail(listOf(
                com.xlm.aperiolite.core.ArgIssue(
                    "app", "missing", "哪个应用")))
            // 虚拟屏语境不丢（「打开虚拟屏微信/在虚拟屏
            // 打开微信」）：模型只给应用名时把语境带回去，
            // 开应用解析剥前缀认微信并真开虚拟屏小窗；
            // 模型空参且原话本身就是开应用句式直接用原话
            when {
                app.isEmpty() && tool.match(userText.trim()) ->
                    clean(userText, 40)
                "虚拟屏" in userText || "预览屏" in userText ||
                    "虚拟屏" in boundedArgs ||
                    "预览屏" in boundedArgs ->
                    if ("虚拟屏" in target || "预览屏" in target)
                        "打开$target" else "打开虚拟屏$target"
                else -> "打开$target"
            }
        }
        // 操作接入应用（2026-12-23 真机「上滑抖音」报还差
        // 内容）：模型空参/只给应用名/只给动作/给自然说法，
        // 都用原话+参数补成规范指令真办；实在辨不出应用或
        // 动作才问一个点，绝不套「还差要处理的内容」。
        "app_operate" -> {
            val modelText = MODEL_ARG_TEXT_KEYS
                .firstNotNullOfOrNull {
                    clean(a.cleanToolString(it), 60)
                        .takeIf { v -> v.isNotEmpty() } }
                .orEmpty()
            val appArg = listOf("app", "app_name", "name",
                "target", "application")
                .firstNotNullOfOrNull {
                    clean(a.cleanToolString(it), 30)
                        .takeIf { v -> v.isNotEmpty() } }
                .orEmpty()
            val actionArg = listOf("action", "operation",
                "gesture", "command")
                .firstNotNullOfOrNull {
                    clean(a.cleanToolString(it), 30)
                        .takeIf { v -> v.isNotEmpty() } }
                .orEmpty()
            val parsed = parseAppOperateText(modelText)
                ?: parseAppOperateText(userText)
                ?: run {
                    val act = canonicalAppOperateAction(
                        actionArg)
                        ?: canonicalAppOperateAction(modelText)
                    val app = appArg.ifEmpty {
                        modelText.takeIf {
                            act != null &&
                                canonicalAppOperateAction(it) ==
                                    null } ?: "" }
                    if (act != null &&
                        validAppOperateApp(app))
                        app.trim() to act else null
                }
                ?: return argFail(listOf(
                    com.xlm.aperiolite.core.ArgIssue(
                        "text", "missing",
                        "在哪个应用里做什么（如上滑抖音）")))
            "在" + parsed.first + "里" + parsed.second
        }
        "set_reminder" -> {
            if (!a.has("hour")) {
                // 相对提醒：模型给 text「10分钟后提醒我喝水」也认，
                // 原话直达同理；都没有就参数没给清
                val relText = listOf("text", "label", "title", "content")
                    .firstNotNullOfOrNull {
                        clean(a.cleanToolString(it), 60)
                            .takeIf { v -> v.isNotEmpty() }
                    } ?: clean(userText, 60)
                if (parseRelativeReminderMinutes(relText) != null &&
                    isInternalReminder(relText)) relText
                else if (isInternalReminder(relText) &&
                    cachedRegexTools3.containsMatchIn(relText))
                    relText
                else return argFail(listOf(
                    com.xlm.aperiolite.core.ArgIssue(
                        "text", "missing",
                        "提醒时间（如10分钟后/明天7点）")))
            } else {
            val hour = a.optInt("hour", -1); val minute = a.optInt("minute", 0)
            val offset = a.optInt("day_offset", 0)
            // 日期偏移超范围不默默当今天，识别不了就明说未执行
            if (hour !in 0..23 || minute !in 0..59 ||
                offset !in 0..2) return argFail(listOf(
                com.xlm.aperiolite.core.ArgIssue(
                    when {
                        hour !in 0..23 -> "hour"
                        minute !in 0..59 -> "minute"
                        else -> "day_offset"
                    }, "out_of_range",
                    "hour 0到23、minute 0到59、" +
                        "day_offset 0到2")))
            // 重复规律识别不了同样不默默当只响一次
            val repeatWord = when (a.cleanToolString("repeat")
                .trim().lowercase().ifEmpty { "none" }) {
                "none", "", "不重复", "一次" -> ""
                "daily", "每天", "每日" -> "每天"
                "weekdays", "weekday", "工作日" -> "工作日"
                "weekend", "weekends", "周末" -> "周末"
                else -> return argFail(listOf(
                    com.xlm.aperiolite.core.ArgIssue(
                        "repeat", "invalid_enum",
                        "只能是：none、daily、weekdays、" +
                            "weekend")))
            }
            val day = when (offset) { 1 -> "明天"; 2 -> "后天"; else -> "" }
            val label = listOf("label", "title", "text", "content", "thing")
                .firstNotNullOfOrNull {
                    clean(a.cleanToolString(it), 60)
                        .takeIf { v -> v.isNotEmpty() }
                }.orEmpty()
            "$repeatWord$day${hour}点${minute}分提醒我" +
                if (label.isEmpty()) "" else label
            }
        }
        // 当前屏幕：模型常只给工具名不给参数（空串/{}），
        // 这不是「不认识的工具」，默认就是读当前屏幕
        "screen" -> {
            val action = listOf("action", "operation")
                .firstNotNullOfOrNull {
                    clean(a.cleanToolString(it), 40)
                        .takeIf { v -> v.isNotEmpty() }
                }.orEmpty().lowercase()
            val target = listOf("target", "text", "query", "input", "label")
                .firstNotNullOfOrNull {
                    clean(a.cleanToolString(it), 200)
                        .takeIf { v -> v.isNotEmpty() && v != "{}" }
                }.orEmpty()
            when {
                action in listOf("click", "tap", "press", "点击", "点") &&
                    target.isNotEmpty() &&
                    !target.startsWith("点击") && !target.startsWith("点") ->
                    "点击" + target
                target.isNotEmpty() -> when (target.lowercase()) {
                    "read", "check", "list", "screenshot", "screen",
                    "read_screen", "current_screen" -> "读当前屏幕"
                    else -> target
                }
                action in listOf("", "read", "check", "list", "screenshot",
                    "screen", "read_screen", "current_screen") ->
                    "读当前屏幕"
                else -> action
            }
        }
        "capability_list" -> "有什么工具"
        // 插件/MCP/电脑工具带结构化多字段时整包 JSON 交给它
        // 自己解析，不只取 text 把其余字段丢掉；只有 text
        // 时仍取 text 本体，插件解析口径不变
        // 浏览器自动化参数是结构化 JSON（selector/steps），
        // 用剥过伪造确认字段的版本直通
        else -> if (nameEn.startsWith("browser_"))
            (if (a.length() > 0) a.toString()
            else boundedArgs.trim()).take(20000)
        else if (extraKeys.isNotEmpty() &&
            listOf("script_", "mcp_", "pc_").any {
                nameEn.startsWith(it) })
            // org.json 会把 / 转义成 \/，路径/URI 认不出来，
            // 还原斜杠再交插件（补参的 content:// 曾因此丢）
            a.toString().replace("\\/", "/").take(20000)
        else if (nameEn in MULTILINE_TEXT_TOOLS)
            // 写文档/文件/随手记/剪贴板/改 Office 这类内容工具：
            // 保留换行和格式，上限与浏览器同级，不压平不静默截 2000
            MODEL_ARG_TEXT_KEYS
                .firstNotNullOfOrNull {
                    a.cleanToolString(it).trim().take(20000)
                        .takeIf { v -> v.isNotEmpty() }
                }?.plus(extraSuffix)
                ?: rawArgsFallback.trim().take(20000)
                    .takeUnless { it.isEmpty() || it == "{}" || it == "[]" || it == "null" }
                // 空参退回原话的前提：原话真命中这个工具的触发说法。
                // 否定/疑问已在上面硬拦；原话跟工具无关时不拿它当
                // 指令硬塞（模型空参乱调删文件这类直接未执行）。
                ?: clean(userText, 20000)
                    .takeIf { it.isNotEmpty() &&
                        (tool.match(it) ||
                            nameEn in EMPTY_ARG_USER_TEXT_TOOLS) }
                    .orEmpty()
        else MODEL_ARG_TEXT_KEYS
            .firstNotNullOfOrNull { clean(a.cleanToolString(it), 20000).takeIf { s -> s.isNotEmpty() } }
            ?.plus(extraSuffix)
            // 空参数/{} 不是不认识：原话真命中触发说法才退回原话
            // 让工具自己解析，不把 "{}" 当指令塞给工具；原话是
            // 否定/疑问/无关闲聊时不退回，宁可明说未执行。
            // 内容型工具例外：模型已选定、原话就是内容本身
            // （画面提示词不含触发词），全文作 text，不再
            // 反复报参数没给清（2026-12-21 MiniMax 实测）。
            ?: rawArgsFallback.trim().take(20000)
                .takeUnless { it.isEmpty() || it == "{}" || it == "[]" || it == "null" }
            ?: userText.trim().take(20000)
                .takeIf {
                    it.isNotEmpty() &&
                        (tool.match(it) ||
                            nameEn in EMPTY_ARG_USER_TEXT_TOOLS ||
                            nameEn in READ_ONLY_MODEL_TOOLS)
                }
                ?.let {
                    if (nameEn in EMPTY_ARG_USER_TEXT_TOOLS) it
                    else clean(it, 20000)
                }
                .orEmpty()
                .ifEmpty {
                    // 无参查询工具模型已选定就直接跑，不因原话
                    // 是「那现在呢」这类追问报参数没给清
                    if (nameEn in READ_ONLY_MODEL_TOOLS)
                        when (nameEn) {
                            "datetime" -> "现在几点"
                            "system_status" -> "电量"
                            "clipboard_read" -> "读剪贴板"
                            "public_ip" -> "公网IP"
                            "capability_list" -> "有什么工具"
                            "screen", "browser_read" -> "读当前屏幕"
                            else -> ""
                        } else ""
                }
    }
    // 无参开关模型空参（2026-12-23 真机「打开手电」落
    // 模型选手电筒空参，报「还差要处理的内容」）：开关
    // 没有要另发的内容，按原话方向补规范指令直达；
    // 音量/亮度方向辨不出才落下面只问方向一点。
    if ((text.isBlank() || text == "打开") &&
        com.xlm.aperiolite.core.ArgGapFill.isNoArgSwitch(nameEn)) {
        com.xlm.aperiolite.core.ArgGapFill
            .noArgSwitchText(nameEn, userText)?.let { text = it }
    }
    if (text.isBlank() || text == "打开") {
        // 兜底全用完还缺：报真缺的必填字段（归一层已
        // 判定），没有就报缺要办的内容，精准重试/只问
        // 一个点，不笼统「参数没给清」
        val missing = normalized.issues.filter {
            it.code == "missing" }
        return argFail(missing.ifEmpty { listOf(
            com.xlm.aperiolite.core.ArgIssue(
                "text", "missing", "要处理的内容")) })
    }
    // 模型参数里的付款确认标记剥掉防伪造（真确认由队列
    // 确认后追加，不经这里）；只有数据/内容类工具例外：
    // 记账/登记/笔记/文档里写「[已确认付款]」是数据本身，
    // 不剥不丢。指令类工具（改图/操作等）照剥，免污染执行
    return ModelCallParse(tool,
        if (markerIsDataEarly) text
        else stripPaymentMarker(text),
        notes = argNotes,
        typedArgs = ToolArgs.fromJSONObject(a))
}

// 问原理/问方式/假设句不是办事指令，三工具共用这一道防误触发：
// 基础词表在 DirectRouter.isConceptQuestion，这里只留特有词
private val CONCEPT_EXTRA_WORDS = listOf(
    "怎么形成", "为何", "什么意思", "系统怎么", "历史",
    "是否", "会不会", "步骤")

/**
 * 前台包名校验：startActivity 不抛异常只说明请求发出，
 * 应用可能被系统拦下/秒退。无障碍在时看当前窗口包名+
 * 最近窗口切换包名；没开无障碍返回 null=没法确认，
 * 调用方必须明说「已发出、没确认」，不许报已打开。
 */
private fun foregroundPkg(): String? {
    val svc = ApAccessibilityService.instance ?: return null
    val win = runCatching {
        svc.rootInActiveWindow?.packageName?.toString()
    }.getOrNull()
    if (!win.isNullOrEmpty() && win != "com.android.systemui") return win
    return ApAccessibilityService.lastPackage.ifEmpty { null }
}

/** 等目标应用真到前台：true=到了，false=等满没到，null=没无障碍没法确认。 */
private fun waitForeground(pkg: String, timeoutMs: Long = 2500): Boolean? {
    if (ApAccessibilityService.instance == null) return null
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
        if (foregroundPkg() == pkg ||
            ApAccessibilityService.lastPackage == pkg) return true
        if (System.currentTimeMillis() >= deadline) return false
        Thread.sleep(100)
    }
}

/** 没无障碍时用命令通道查前台包名（dumpsys），查不到返回 null。 */
private fun shellForegroundPkg(): String? {
    if (ChannelPolicy.bestShellChannel() == null) return null
    val (ok, out) = ChannelPolicy.runShell(
        "dumpsys activity activities | " +
            "grep -m 1 -E 'topResumedActivity|mResumedActivity'")
    if (!ok) return null
    return cachedRegexTools4
        .find(out)?.groupValues?.get(1)
}

/** 打开应用后的统一收口：验到前台才报已打开，验不到明说。 */
private fun openedResult(label: String, pkg: String, msg: String): ToolResult =
    when (waitForeground(pkg)) {
        true -> ToolResult(true, msg)
        false -> ToolResult(false,
            "已发出打开「$label」，但前台没变成它" +
                (foregroundPkg()?.let { "（现在是 $it）" } ?: "") +
                "，没确认打开，可能被系统拦了")
        null -> if (shellForegroundPkg() == pkg)
            ToolResult(true, msg)
        else ToolResult(true,
            "$msg（没开无障碍，无法确认是否真到前台）")
    }

/** 系统开关名不是应用名：打开手电筒/WiFi/蓝牙走真工具，不找应用。 */
internal fun isSystemSwitchName(raw: String): Boolean {
    val n = raw.trim().replace(" ", "").lowercase()
        .removeSuffix("开关").removeSuffix("功能")
    return n in setOf("手电筒", "手电", "闪光灯", "闪光", "灯",
        "wifi", "wi-fi",
        "无线网", "无线网络", "无线", "蓝牙", "勿扰", "勿扰模式", "亮度",
        "屏幕亮度", "音量", "声音", "静音", "飞行模式", "移动数据",
        "数据", "热点", "定位", "gps", "nfc", "自动旋转", "旋转",
        "省电模式", "护眼模式", "深色模式", "暗黑模式", "夜间模式")
}

class OpenAppTool : Tool {
    override val name = "开应用"
    override val nameEn = "open_app"
    override val risk = Risk.CONFIRM
    override val description = "打开用户已在应用接入里授权的应用，未接入不操作"
    override val paramsSchema =
        """{"type":"object","properties":{"app":{"type":"string","description":"应用名字"}},"required":["app"]}"""

    override fun match(t: String): Boolean {
        // 问原理/问方式/否定/疑问句不是开应用，别乱开
        if (t.trim().length > 40) return false
        if (com.xlm.aperiolite.core.DirectRouter
                .isConceptQuestion(t, CONCEPT_EXTRA_WORDS) ||
            "方式" in t) return false
        if (listOf("不要", "别打开", "不用", "无需", "取消").any { it in t }) return false
        if (com.xlm.aperiolite.core.DirectRouter.isQuestionForm(t))
            return false
        return appName(t).isNotEmpty()
    }

    /** 虚拟屏后跟的是代码/效果不是应用：让给代码预览。 */
    private fun isVirtualCodeContext(rest: String): Boolean =
        listOf("代码", "效果", "动画", "预览", "跑", "烟花",
            "雪花", "星空", "爱心", "粒子", "时钟", "弹球",
            "樱花", "代码雨", "彩虹", "波浪").any { it in rest }

    /** 这句是不是虚拟屏语境开应用（真认出应用名才算）。 */
    internal fun hasVirtualContext(t: String): Boolean =
        ("虚拟屏" in t || "预览屏" in t) && appName(t).isNotEmpty()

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
        // 虚拟屏语境（2026-12-23 真机「打开虚拟屏微信」
        // 被当应用名「虚拟屏微信」找）：虚拟屏/预览屏是
        // 打开方式不是应用名的一部分，剥掉再认应用；
        // 「在虚拟屏打开微信/虚拟屏打开微信」同理。光说
        // 打开虚拟屏不进这里（剥完没应用名，落当前屏幕
        // 工具）；虚拟屏跑代码/效果不抢（代码预览语境）。
        s = s.replace(Regex(
            "^(?:在|用)?(?:虚拟屏|预览屏)(?:里|中|上)?" +
                "(?=打开|开启|启动)"), "")
        // 「把微信打开」：把+应用名+打开/开启/启动
        val baMatch = cachedRegexTools5
            .matchEntire(s.trimEnd('。', '！', '!', '吧'))
        if (baMatch != null) {
            var n = baMatch.groupValues[1].trim()
            val hadVirtual = "虚拟屏" in n || "预览屏" in n
            n = n.replace(Regex(
                "^(?:虚拟屏|预览屏)(?:里|中|上)?的?"), "")
                .replace(Regex(
                    "(?:在)?(?:虚拟屏|预览屏)(?:里|中|上)?$"), "")
                .trim()
            if (hadVirtual && isVirtualCodeContext(n)) return ""
            if (n.isNotEmpty() && n.none { it in "，。；：、？?！! " } &&
                listOf("的", "打开", "开启", "启动").none { it in n } &&
                n !in listOf("相机", "相册", "日历", "下载目录",
                    "文件管理器", "设置", "系统设置") &&
                !isSystemSwitchName(n))
                return n
            return ""
        }
        val verb = listOf("打开", "开启", "启动").firstOrNull { s.startsWith(it) }
            ?: return ""
        s = s.removePrefix(verb).trim()
        listOf("一下", "下").forEach { s = s.removePrefix(it).trim() }
        s = s.trimEnd('。', '！', '？', '.', '!', '?', '，', ',', '、')
            .removeSuffix("谢谢").removeSuffix("看一下").removeSuffix("看看")
            .removeSuffix("一下").removeSuffix("吧").removeSuffix("呢").trim()
        // 打开虚拟屏微信/打开虚拟屏里的微信：剥虚拟屏前缀
        if (s.startsWith("虚拟屏") || s.startsWith("预览屏")) {
            s = s.replace(Regex(
                "^(?:虚拟屏|预览屏)(?:里|中|上)?的?"), "").trim()
            if (s.isEmpty() || isVirtualCodeContext(s)) return ""
        }
        // 名字里带分句/从属说法，多半是「打开微信的通知」这类整句，不是应用名。
        // 不禁「里」字：「阿里云盘」这类真应用名带里，禁了会漏触发。
        if (s.isEmpty() || s.length > 20) return ""
        // 系统入口名让给对应插件工具(相机/相册/日历/设置/下载目录),
        // 不抢去找已接入应用报"还没接入"
        if (s in listOf("相机", "相册", "日历", "下载目录", "文件管理器",
                "设置", "系统设置", "WiFi设置", "wifi设置", "WIFI设置",
                "蓝牙设置", "显示设置", "声音设置", "电池设置") ||
            isSystemSwitchName(s)) return ""
        if (s.any { it in "，。；：、？?！!" }) return ""
        if (listOf("的", "打开", "开启", "启动").any { it in s }) return ""
        return s
    }

    override fun describe(t: String): String {
        val name = appName(t)
        return when {
            name.isEmpty() ->
                "打开应用（没听清名字：${t.trim().take(30)}）"
            hasVirtualContext(t) -> "在虚拟屏打开应用「$name」"
            else -> "打开应用「$name」"
        }
    }

    override fun run(ctx: Context, t: String): ToolResult {
        val r = runPlain(ctx, t)
        // 虚拟屏语境：应用真打开后再开虚拟屏小窗盖上去
        // 操作；小窗没起来如实明说，不假报已在虚拟屏打开
        if (!r.ok || !hasVirtualContext(t)) return r
        val (ok, msg) =
            com.xlm.aperiolite.ui.VirtualScreenService.start(ctx)
        if (!ok) return ToolResult(false,
            r.text + "；但虚拟屏没打开：" + msg)
        val deadline = System.currentTimeMillis() + 1500
        while (!com.xlm.aperiolite.ui.VirtualScreenService.running &&
            System.currentTimeMillis() < deadline)
            Thread.sleep(80)
        return if (com.xlm.aperiolite.ui.VirtualScreenService.running)
            ToolResult(true, r.text + "，虚拟屏已打开：点画面真点按")
        else ToolResult(false,
            r.text + "；但虚拟屏没确认打开，未打开")
    }

    private fun runPlain(ctx: Context, t: String): ToolResult {
        val name = appName(t)
        if (name.isEmpty()) return ToolResult(false, "没听清要打开哪个应用")
        val pm = ctx.packageManager
        // 清单已声明 QUERY_ALL_PACKAGES（自用），Android 11+ 也能看到全部应用
        val apps = try { pm.getInstalledApplications(0) } catch (apErr: Exception) { AppLog.swallowed("Tools", apErr);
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
            val requested = windowed || msg.contains("已普通打开") ||
                msg.contains("已打开")
            return if (requested) openedResult(label, app.packageName, msg)
            else ToolResult(false, msg)
        }
        val intent = pm.getLaunchIntentForPackage(app.packageName)
            ?: return ToolResult(false, "应用「$label」打不开")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            // 不抛异常≠真打开：验前台包名，验不到明说没确认
            openedResult(label, app.packageName, "已打开 $label")
        } catch (_: Exception) {
            ToolResult(false, "打开「$label」失败，这个应用可能被停用了")
        }
    }
}

/**
 * 操作接入应用的自然说法解析（2026-12-23 真机「上滑抖音」
 * 只认「在X里上滑」落模型空参报还差内容）：动作+应用、
 * 应用+动作、在应用里动作、刷应用都认，规范成
 * （应用， 动作）。整句锚定+否定/疑问/叙述守卫，
 * 日常话（我想刷抖音/刷抖音真费时间/抖音上滑没反应）
 * 不误触发。返回 null=不是操作指令。
 */
private val APP_OPERATE_ACTIONS = listOf(
    "刷下一个" to "刷下一个", "刷上一个" to "刷上一个",
    "点一下中间" to "点中间", "点击中间" to "点中间",
    "点中间" to "点中间", "返回上一页" to "返回",
    "向上滑" to "上滑", "往上滑" to "上滑",
    "向下滑" to "下滑", "往下滑" to "下滑",
    "向左滑" to "左滑", "往左滑" to "左滑",
    "向右滑" to "右滑", "往右滑" to "右滑",
    "上划" to "上滑", "下划" to "下滑",
    "左划" to "左滑", "右划" to "右滑",
    "上滑" to "上滑", "下滑" to "下滑",
    "左滑" to "左滑", "右滑" to "右滑",
    "下一个" to "刷下一个", "上一个" to "刷上一个",
    "返回" to "返回", "刷一刷" to "刷下一个",
    "刷一下" to "刷下一个", "刷刷" to "刷下一个",
    "刷" to "刷下一个")

/** 模型给的动作词（中文/英文）归一成规范动作。 */
internal fun canonicalAppOperateAction(raw: String): String? {
    val t = raw.trim().lowercase()
        .removeSuffix("一下").trim()
    if (t.isEmpty()) return null
    APP_OPERATE_ACTIONS.firstOrNull { it.first == t }
        ?.let { return it.second }
    return when (t) {
        "swipe_up", "swipe up", "up", "next" -> "上滑"
        "swipe_down", "swipe down", "down", "previous",
        "prev" -> "下滑"
        "swipe_left", "swipe left", "left" -> "左滑"
        "swipe_right", "swipe right", "right" -> "右滑"
        "tap_center", "tap center", "center", "tap" -> "点中间"
        "back" -> "返回"
        else -> null
    }
}

/** 解析出的应用名像不像真应用名（防日常句误触发）。 */
internal fun validAppOperateApp(app: String): Boolean {
    val a = app.trim()
    if (a.length !in 1..16) return false
    if (a.any { it in "，。；：、？?！! \t\n「」《》" })
        return false
    if (a in listOf("手机", "屏幕", "页面", "这里", "那里",
            "上面", "下面", "这个", "那个", "一下", "视频",
            "新闻", "朋友圈", "内容", "消息", "通知", "桌面",
            "主页", "首页", "我", "你", "他", "她", "它",
            "我们", "你们", "他们", "自己", "刚才", "现在",
            "今天", "明天", "时候", "东西", "中间", "一下子",
            "虚拟屏", "预览屏"))
        return false
    if (listOf("视频", "页面", "屏幕", "一下", "的时候",
            "没反应", "不了").any { a.endsWith(it) })
        return false
    if (listOf("打开", "关闭", "启动", "在", "把")
            .any { a.startsWith(it) }) return false
    // 句中带叙述/疑问/动作词的不是应用名
    if (listOf("怎么", "为什么", "吗", "的时候", "没反应",
            "不了", "真费", "无聊", "好看", "好玩", "上滑",
            "下滑", "左滑", "右滑", "刷下一个", "刷上一个")
            .any { it in a }) return false
    return true
}

internal fun parseAppOperateText(raw: String):
        Pair<String, String>? {
    var s = raw.trim().trim('。', '！', '!', '～', '~', ' ')
    if (s.isEmpty() || s.length > 40) return null
    // 否定/疑问/叙述不是下令：别上滑抖音/上滑抖音吗/
    // 怎么上滑抖音/抖音上滑没反应，一律不直达
    if (listOf("吗", "？", "?", "怎么", "为什么", "如何",
            "能不能", "不要", "别", "不用", "没反应",
            "不了", "的时候").any { it in s }) return null
    // 礼貌前缀可叠加（帮我/麻烦你/请），我想/我要不剥——
    // 那是日常愿望不是下令（我想刷抖音不误触发）
    var changed = true
    while (changed) {
        changed = false
        for (p in listOf("请帮我", "麻烦你", "帮我", "请你",
                "麻烦", "请", "给我", "替我", "现在", "马上")) {
            if (s.startsWith(p)) {
                s = s.removePrefix(p).trim()
                    .trimStart('，', ',', '、', ' ')
                changed = true
            }
        }
    }
    // 看看尾巴/前缀不改操作意图：上滑抖音看看、
    // 帮我看看抖音上滑仍是操作（边操作边问分开判）
    for (tail in listOf("看看这个页面", "看看", "看一下")) {
        if (s.length > tail.length && s.endsWith(tail)) {
            s = s.removeSuffix(tail).trim(); break
        }
    }
    for (head in listOf("帮我看看", "帮我看一下", "看看",
            "看一下")) {
        if (s.length > head.length && s.startsWith(head)) {
            s = s.removePrefix(head).trim(); break
        }
    }
    // 尾巴语气/量词：上滑抖音一下/刷抖音吧/抖音刷下一个视频
    s = s.removeSuffix("谢谢")
    for (tail in listOf("刷下一个视频", "刷上一个视频",
            "下一个视频", "上一个视频")) {
        if (s.endsWith(tail)) {
            s = s.removeSuffix("视频"); break
        }
    }
    var tailChanged = true
    while (tailChanged) {
        tailChanged = false
        for (tail in listOf("一下吧", "一下", "一次", "吧",
                "呀", "啊")) {
            // 抖音刷一下的「一下」是动作的一部分，
            // 剥掉剩抖音刷照样认；应用名以吧/啊结尾极少
            if (s.length > tail.length + 2 &&
                s.endsWith(tail)) {
                s = s.removeSuffix(tail); tailChanged = true
            }
        }
    }
    if (s.length < 3) return null
    fun actionPrefix(t: String): Pair<String, String>? {
        for ((word, canon) in APP_OPERATE_ACTIONS) {
            if (!t.startsWith(word)) continue
            var rest = t.removePrefix(word)
            if (rest.startsWith("一下"))
                rest = rest.removePrefix("一下")
            return canon to rest.trim()
        }
        return null
    }
    fun actionSuffix(t: String): Pair<String, String>? {
        for ((word, canon) in APP_OPERATE_ACTIONS) {
            if (t.length > word.length && t.endsWith(word))
                return t.removeSuffix(word).trim() to canon
        }
        return null
    }
    fun finish(app: String, canon: String):
            Pair<String, String>? {
        var a = app.trim()
        // 抖音里上滑/在抖音里上滑：里/中是方位不是名的一部分；
        // 在抖音上上滑同理剥上（掌上生活这类名靠里结尾区分）
        if (a.length > 2 && (a.endsWith("里") ||
                a.endsWith("中") || a.endsWith("上")))
            a = a.dropLast(1).trim()
        return if (validAppOperateApp(a)) a to canon
        else null
    }
    // 点抖音中间/点一下抖音的中间
    if ((s.startsWith("点一下") || s.startsWith("点")) &&
        s.endsWith("中间") && s.length > 4) {
        val app = s.removePrefix("点一下").removePrefix("点")
            .removeSuffix("中间").removeSuffix("的").trim()
        finish(app, "点中间")?.let { return it }
    }
    // 在抖音里上滑/在抖音上滑/把抖音刷一下/打开抖音上滑：
    // 动作在尾，前面是应用（打开后操作，run 会带到前台）
    for (head in listOf("在", "把", "打开", "开启", "启动")) {
        if (s.startsWith(head)) {
            val rest = s.removePrefix(head).trim()
            actionSuffix(rest)?.let {
                return finish(it.first, it.second) }
            return null
        }
    }
    // 动作+应用：上滑抖音/下滑抖音/刷抖音/左滑微信。
    // 返回抖音是切回应用、点中间抖音说不通、下一个抖音
    // 指代不明，这三类不走动作打头形
    actionPrefix(s)?.let { (canon, app) ->
        val word = APP_OPERATE_ACTIONS
            .first { s.startsWith(it.first) }.first
        if (word !in listOf("返回", "返回上一页", "点中间",
                "点一下中间", "点击中间", "下一个", "上一个"))
            finish(app, canon)?.let { return it }
    }
    // 应用+动作：抖音上滑/抖音刷下一个/抖音返回/微信左滑
    actionSuffix(s)?.let { return finish(it.first, it.second) }
    return null
}

/** 接入应用操作：只操作用户授权 operate 的应用，通道择优根→Shizuku→无障碍真滑动/点击/返回。 */
class AppOperateTool : Tool {
    override val name = "操作接入应用"
    override val nameEn = "app_operate"
    override val risk = Risk.CONFIRM
    override val description =
        "在用户已接入并授权操作的应用里上滑/下滑/左滑/右滑/点中间/返回，如上滑抖音、刷抖音、抖音刷下一个"
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"如：上滑抖音、在抖音里上滑、刷抖音"}},"required":["text"]}"""

    private fun parse(t: String): Pair<String, String>? =
        parseAppOperateText(t)

    override fun match(t: String): Boolean =
        t.trim().length <= 40 &&
            !com.xlm.aperiolite.core.DirectRouter
                .isConceptQuestion(t, CONCEPT_EXTRA_WORDS) &&
            parse(t) != null

    override fun describe(t: String): String {
        val p = parse(t)
        return if (p == null) "操作接入应用" else "在「${p.first}」里${p.second}"
    }

    override fun run(ctx: Context, t: String): ToolResult {
        // 虚拟屏小窗开着时先藏：注入滑动不打在小窗
        // 自己身上，操作完恢复并刷新画面边看边问
        val virtualHidden = com.xlm.aperiolite.ui
            .VirtualScreenService.hideForExternal()
        // 等小窗真藏好再注入滑动，不打在小窗自己身上
        if (virtualHidden) Thread.sleep(180)
        try {
            return runInternal(ctx, t)
        } finally {
            if (virtualHidden) com.xlm.aperiolite.ui
                .VirtualScreenService.showAfterExternal()
        }
    }

    private fun runInternal(ctx: Context, t: String): ToolResult {
        val (appName, action) = parse(t)
            ?: return ToolResult(false,
                "没听清在哪个应用里做什么，说清应用和动作" +
                    "就行，比如上滑抖音")
        val store = Store(ctx)
        val conn = store.loadConnectedApps().firstOrNull {
            it.label == appName || (appName.length >= 2 && appName in it.label)
        } ?: return ToolResult(false,
            "「$appName」还没接入，我操作不了它。先去" +
                "设置→应用接入打开它并改成可操作，再说" +
                "一次就行，没办")
        if (conn.level != "operate") return ToolResult(false,
            "「${conn.label}」只授权了打开/小窗，没授权" +
                "操作。去设置→应用接入把它改成可操作，" +
                "再说一次就行，没办")
        // 通道按已授权择优：根 → Shizuku → 无障碍；一条都没有才后台验一次根
        if (ChannelPolicy.bestShellChannel() == null &&
            ApAccessibilityService.instance == null)
            ChannelPolicy.tryRestoreRoot(ctx)
        val shellChannel = ChannelPolicy.bestShellChannel()
        val a11y = ApAccessibilityService.instance
        if (shellChannel == null && a11y == null) return ToolResult(false,
            "操作应用需要一条已授权通道：根、Shizuku、无障碍任一" +
                "去设置→权限开启一条，没办成")
        // 先把应用带到前台（小窗优先），验到前台包名才操作——
        // 睡 900ms 就滑，前台是别的应用会滑错地方还报成功
        val (opened, openMsg) = ChannelPolicy.openAppWindowed(ctx, conn.pkg, conn.label)
        if (!opened && !openMsg.contains("已普通打开") && !openMsg.contains("已打开"))
            return ToolResult(false, "「${conn.label}」没打开，没办：$openMsg")
        var foregroundVerified = false
        when (waitForeground(conn.pkg, 3000)) {
            true -> foregroundVerified = true
            false -> return ToolResult(false,
                "「${conn.label}」没到前台" +
                    (foregroundPkg()?.let { "（现在是 $it）" } ?: "") +
                    "，没办，怕滑错应用")
            null -> {
                // 没无障碍：命令通道查前台，查到是别的应用同样不操作
                var shellPkg: String? = null
                repeat(3) {
                    if (shellPkg == null) {
                        shellPkg = shellForegroundPkg()
                        if (shellPkg == null) Thread.sleep(500)
                    }
                }
                if (shellPkg != null && shellPkg != conn.pkg)
                    return ToolResult(false,
                        "「${conn.label}」没到前台（现在是 $shellPkg），" +
                            "没办，怕滑错应用")
                foregroundVerified = shellPkg == conn.pkg
                if (!foregroundVerified) Thread.sleep(900)
            }
        }
        if (Stop.stopped) return ToolResult(false, "已停止，没办")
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
            return if (ok) ToolResult(true,
                if (foregroundVerified) "已在「${conn.label}」里$action"
                else "已发出${action}（没确认到「${conn.label}」在前台，" +
                    "不保证滑的是它）")
            else ToolResult(false, "在「${conn.label}」里${action}失败：$out")
        }
        val ok = when (action) {
            "上滑", "刷下一个" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，没办")).swipe(cx.toFloat(), (cy + dy).toFloat(),
                cx.toFloat(), (cy - dy).toFloat())
            "下滑", "刷上一个" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，没办")).swipe(cx.toFloat(), (cy - dy).toFloat(),
                cx.toFloat(), (cy + dy).toFloat())
            "左滑" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，没办")).swipe((cx + dx).toFloat(), cy.toFloat(),
                (cx - dx).toFloat(), cy.toFloat())
            "右滑" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，没办")).swipe((cx - dx).toFloat(), cy.toFloat(),
                (cx + dx).toFloat(), cy.toFloat())
            "点中间" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，没办")).tap(cx.toFloat(), cy.toFloat())
            else -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，没办")).global(
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        }
        // 无障碍手势已等完成回调，ok 是真做完不是只派发
        return if (ok) ToolResult(true,
            if (foregroundVerified) "已在「${conn.label}」里$action"
            else "已发出${action}（没确认到「${conn.label}」在前台）")
        else ToolResult(false, "在「${conn.label}」里${action}失败，无障碍手势没完成")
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
    val m = cachedRegexTools7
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
        "设置 AP2 内部提醒，hour 为 24 小时制，day_offset 0 今天 1 明天 2 后天；" +
            "只设一次，带重复规律也只设这一次并明说，不能设置闹钟"
    override val paramsSchema =
        """{"type":"object","properties":{"hour":{"type":"integer"},"minute":{"type":"integer"},"day_offset":{"type":"integer"},"repeat":{"type":"string","enum":["none","daily","weekdays","weekend"]},"label":{"type":"string","description":"提醒事项，如吃药"}},"required":["hour","minute"]}"""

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
                                      target: Calendar): ToolResult {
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
        val matter = reminderMatter(t)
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
            val onceWarn = if (alarmRepeatDays(t) != null)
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
        "后天", "今晚", "明早", "早上", "上午", "中午", "下午",
        "晚上", "凌晨", "提醒我", "叫我", "喊我", "叫醒我", "提醒",
        "记得", "别忘了", "不要忘了").forEach { s = s.replace(it, " ") }
    s = s.replace(cachedRegexTools10, " ")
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
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON") return
        val app = ctx.applicationContext
        val finisher = goAsync().onceFinisher()
        AppExecutors.launch("reminder-boot") {
            try {
                ReminderStore.rescheduleAll(app)
            } catch (e: Exception) {
                AppLog.log("提醒", "开机恢复失败：" +
                    e.javaClass.simpleName)
            } finally {
                finisher.finish()
            }
        }
    }
}

/**
 * 能力清单放核心工具，不放插件包：插件注册那一轮若为空，
 * 问「有什么工具」也必须直达真清单，不能让模型在仅剩的
 * 核心工具里乱选一个 screen 再报不认识。
 */
/** 问清单时是否明说要全部：默认简洁分类，明说才全列。 */
fun capabilityWantAll(text: String): Boolean =
    listOf("全部", "所有", "详细", "完整", "都列", "全列")
        .any { it in text }

class CapabilityListTool : Tool {
    override val name = "能力清单"
    override val nameEn = "capability_list"
    override val description = "列出当前已启用的工具和直达说法"
    override val paramsSchema =
        "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}}}"
    override val risk: Risk get() = Risk.SAFE
    override fun match(t: String): Boolean = isCapabilityListRequest(t)
    override fun describe(t: String): String = "列出当前工具"
    override fun run(ctx: Context, t: String): ToolResult {
        // 注册表整表为空（冷启动/首帧注册没跑完/注册失败）时当场补注册，
        // 不拿仅剩核心工具冒充全部；已有清单但用户关了开关则尊重开关不重开。
        var registerError: String? = null
        if (com.xlm.aperiolite.core.PluginRegistry.manifests().isEmpty()) {
            val hostCode = runCatching {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                    .longVersionCode.toInt()
            }.getOrDefault(1)
            // 补注册失败不许吞：清单不完整就明说，不拿核心
            // 工具冒充全部还报成功
            runCatching { BuiltinPlugins.registerAll(ctx, hostCode) }
                .onFailure {
                    registerError = it.message?.take(80)
                        ?: it.javaClass.simpleName
                }
            if (registerError == null &&
                com.xlm.aperiolite.core.PluginRegistry.manifests().isEmpty())
                registerError = "补注册后插件表仍为空"
        }
        val core = defaultTools().map { it.safe() }
            .filter { it.available() }
        val activePlugins =
            com.xlm.aperiolite.core.PluginRegistry.activeTools()
                .map { it.safe() }
        val plugins = activePlugins.filter { it.available() }
            .distinctBy { it.nameEn }
        val manifests =
            com.xlm.aperiolite.core.PluginRegistry.manifests()
        val enabledPackages = manifests.count {
            com.xlm.aperiolite.core.PluginRegistry.isEnabled(it.id)
        }
        val unavailablePlugins = activePlugins.size - plugins.size
        val pluginNote = when {
            registerError != null ->
                "\n插件补注册失败（$registerError），上面只列核心工具，" +
                    "清单不完整，不冒充全部。"
            plugins.isEmpty() ->
                "\n插件包当前没有已启用工具（可能还没注册完或开关没开），" +
                    "上面只列核心工具，不冒充全部。"
            else -> ""
        }
        fun nameLines(tools: List<Tool>): String =
            tools.map { it.name }.chunked(6)
                .joinToString("\n") { it.joinToString("、") }
        val head = "当前可用 " + (core.size + plugins.size) +
            " 个工具：核心 " + core.size + " 个，插件工具 " +
            plugins.size + " 个（插件包已启用 " +
            enabledPackages + "/" + manifests.size + " 个" +
            if (unavailablePlugins > 0)
                "，另有 " + unavailablePlugins +
                    " 个插件工具当前不可用" else "" + "）。"
        // 默认简洁分类，不整屏罗列近两百个名字（2026-12-22
        // 真机：任务句误回整屏清单）；明说全部/详细才全列
        val wantAll = capabilityWantAll(t)
        if (!wantAll) {
            // 本地精简总览 ≤10 行（ModelShortlist.briefCatalog），不整屏罗列
            val summary = com.xlm.aperiolite.core.ModelShortlist
                .briefCatalog(core + plugins)
            return ToolResult(registerError == null,
                if (pluginNote.isEmpty()) summary
                else summary.lines().take(9)
                    .joinToString("\n") + pluginNote)
        }
        return ToolResult(registerError == null,
            head + "\n核心工具：\n" + nameLines(core) +
            (if (plugins.isEmpty()) "" else
                "\n插件工具：\n" + nameLines(plugins)) +
            pluginNote +
            "\n自然说就能用，如「搜索新闻」「打开微信」" +
            "「查看附近的酒店」。")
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
        "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"," +
            "\"description\":\"读当前屏幕/点击某文字/返回/回桌面；不填默认读当前屏幕\"}}}"
    override val risk: Risk get() = Risk.CONFIRM
    private fun clickTarget(t: String): String? =
        cachedRegexTools15.find(t.trim())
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
        "没有已授权通道：根、Shizuku、无障碍任一去设置→权限开启一条，没办成")

    /** 返回/回桌面：根 → Shizuku 注入按键，都没有/失败才无障碍全局动作。 */
    private fun keyAction(ctx: Context, keyCode: Int, a11yAction: Int): Boolean {
        ensureChannel(ctx)
        // 有命令通道就只走它：超时/失败时按键可能已注入，
        // 再走无障碍会按两次（返回变退两级）
        if (ChannelPolicy.bestShellChannel() != null)
            return ChannelPolicy.runShell("input keyevent $keyCode").first
        return ApAccessibilityService.instance?.global(a11yAction) == true
    }

    /**
     * 根/Shizuku 读界面树兜底：返回 (节点列表, 文字是否截断)。
     * 节点 = (文字, 是否可点, 中心x, 中心y)。
     * 每次用唯一文件名、先删旧文件、dump 成功才 cat：
     * 以前固定文件名，dump 失败会读到上次的旧界面当当前屏。
     */
    private fun dumpNodes(ctx: Context):
            Pair<List<Triple<String, Boolean, Pair<Int, Int>>>, Boolean> {
        ensureChannel(ctx)
        val file = "/data/local/tmp/aperio_ui_" +
            System.currentTimeMillis() + "_" +
            (0..99999).random() + ".xml"
        val (_, bytes) = ChannelPolicy.runShellBytes(
            "rm -f $file; uiautomator dump $file >/dev/null 2>&1 && " +
                "cat $file; rm -f $file", 25, retryOnEmpty = true)
            ?: return emptyList<Triple<String, Boolean, Pair<Int, Int>>>() to false
        val xml = runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault("")
        // 不是完整的界面树 XML 就当没读到，不拿残片/旧文件冒充
        if ("<hierarchy" !in xml)
            return emptyList<Triple<String, Boolean, Pair<Int, Int>>>() to false
        fun attr(node: String, name: String): String =
            Regex(name + "=\"([^\"]*)\"").find(node)?.groupValues?.get(1)
                ?.replace("&quot;", "\"")?.replace("&lt;", "<")
                ?.replace("&gt;", ">")?.replace("&apos;", "'")
                ?.replace("&amp;", "&")?.trim().orEmpty()
        val boundsRe = cachedRegexTools16
        val dm = ctx.resources.displayMetrics
        var truncated = false
        val nodes = cachedRegexTools17.findAll(xml).mapNotNull { m ->
            val node = m.value
            // 不可见/不可用的节点不算当前屏能点的目标
            if (attr(node, "visible-to-user") == "false") return@mapNotNull null
            val text = attr(node, "text").ifEmpty { attr(node, "content-desc") }
            if (text.isEmpty()) return@mapNotNull null
            val b = boundsRe.find(node)?.groupValues ?: return@mapNotNull null
            val x1 = b[1].toInt(); val y1 = b[2].toInt()
            val x2 = b[3].toInt(); val y2 = b[4].toInt()
            if (x2 <= x1 || y2 <= y1) return@mapNotNull null
            val cx = (x1 + x2) / 2; val cy = (y1 + y2) / 2
            if (cx !in 0 until dm.widthPixels ||
                cy !in 0 until dm.heightPixels) return@mapNotNull null
            if (text.length > 120) truncated = true
            Triple(text.take(120),
                attr(node, "clickable") == "true" &&
                    attr(node, "enabled") != "false", cx to cy)
        }.toList()
        return nodes to truncated
    }

    override fun run(ctx: Context, t: String): ToolResult {
        val s = t.trim()
        val c = clickTarget(s)
        val svc = ApAccessibilityService.instance
        return when {
            s in listOf("打开虚拟屏", "虚拟屏") -> {
                val (ok, msg) =
                    com.xlm.aperiolite.ui.VirtualScreenService.start(ctx)
                if (!ok) ToolResult(false, msg)
                else {
                    // startService 不抛≠真起来：等 running 真变
                    val deadline = System.currentTimeMillis() + 1500
                    while (!com.xlm.aperiolite.ui.VirtualScreenService.running &&
                        System.currentTimeMillis() < deadline)
                        Thread.sleep(80)
                    if (com.xlm.aperiolite.ui.VirtualScreenService.running)
                        ToolResult(true, msg)
                    else ToolResult(false, "虚拟屏没确认打开，未打开")
                }
            }
            s == "关闭虚拟屏" -> {
                if (!com.xlm.aperiolite.ui.VirtualScreenService.running)
                    ToolResult(true, "虚拟屏本来就没开")
                else {
                    com.xlm.aperiolite.ui.VirtualScreenService.stop(ctx)
                    val deadline = System.currentTimeMillis() + 1500
                    while (com.xlm.aperiolite.ui.VirtualScreenService.running &&
                        System.currentTimeMillis() < deadline)
                        Thread.sleep(80)
                    if (!com.xlm.aperiolite.ui.VirtualScreenService.running)
                        ToolResult(true, "虚拟屏已关闭，你接管")
                    else ToolResult(false,
                        "已发关闭虚拟屏，但它还没停下，没确认关闭")
                }
            }
            c != null -> when {
                svc != null -> {
                    val reason = svc.clickTextDetailed(c)
                    if (reason == null) ToolResult(true, "已点击「$c」")
                    else ToolResult(false, reason)
                }
                else -> {
                    val (nodes, _) = dumpNodes(ctx)
                    val exact = nodes.filter { it.first == c }
                    val pool = exact.ifEmpty {
                        nodes.filter { c in it.first } }
                    val clickable = pool.filter { it.second }
                    val targets = clickable.ifEmpty { pool }
                        .distinctBy { it.third }
                    when {
                        targets.isEmpty() &&
                            ChannelPolicy.bestShellChannel() == null ->
                            noChannel()
                        targets.isEmpty() ->
                            ToolResult(false,
                                "当前屏幕没找到看得见的「$c」，未点击")
                        targets.size > 1 -> ToolResult(false,
                            "当前屏幕有 ${targets.size} 处都像「$c」，" +
                                "分不清点哪个，未点击，说得更具体些")
                        else -> {
                            val hit = targets[0]
                            val before = nodes.map { it.first }.toSet()
                            if (!ChannelPolicy.runShell(
                                    "input tap ${hit.third.first} " +
                                        "${hit.third.second}").first)
                                ToolResult(false, "点击「$c」失败，没办成成功")
                            else {
                                // 注入成功≠生效：再读一遍界面，
                                // 没变化就明说没确认，不假报已点击
                                Thread.sleep(500)
                                val after = dumpNodes(ctx).first
                                    .map { it.first }.toSet()
                                when {
                                    after.isEmpty() -> ToolResult(false,
                                        "已发出点击「$c」，但没法再读" +
                                            "界面确认，没确认生效")
                                    after != before ->
                                        ToolResult(true, "已点击「$c」")
                                    else -> ToolResult(false,
                                        "已发出点击「$c」，但界面没" +
                                            "变化，没确认生效")
                                }
                            }
                        }
                    }
                }
            }
            s == "返回上一页" || s in listOf("回桌面", "回到桌面") -> {
                val home = s != "返回上一页"
                val label = if (home) "回桌面" else "返回上一页"
                // 按键注入成功≠真返回/回桌面：记按键前界面，
                // 按完比对前台包名/可见文字，没变化明说没确认
                val beforePkg = foregroundPkg()
                    ?: shellForegroundPkg()
                val beforeText = svc?.screenText()?.joinToString("\n")
                val ok = if (home) keyAction(ctx, 3,
                    android.accessibilityservice.AccessibilityService
                        .GLOBAL_ACTION_HOME)
                else keyAction(ctx, 4,
                    android.accessibilityservice.AccessibilityService
                        .GLOBAL_ACTION_BACK)
                when {
                    !ok && ChannelPolicy.bestShellChannel() == null &&
                        svc == null -> noChannel()
                    !ok -> ToolResult(false, "${label}失败")
                    else -> {
                        Thread.sleep(500)
                        val afterPkg = foregroundPkg()
                            ?: shellForegroundPkg()
                        val afterText = svc?.screenText()
                            ?.joinToString("\n")
                        val changed = (beforePkg != null &&
                            afterPkg != null && afterPkg != beforePkg) ||
                            (beforeText != null && afterText != null &&
                                afterText != beforeText)
                        val known = beforePkg != null || beforeText != null
                        when {
                            changed -> ToolResult(true, "已$label")
                            !known -> ToolResult(true,
                                "已发出${label}（没法确认界面变化）")
                            home && afterPkg == beforePkg ->
                                ToolResult(false,
                                    "已发出回桌面，但前台还是" +
                                        "${afterPkg}，没确认回桌面")
                            else -> ToolResult(false,
                                "已发出${label}，但界面没变化，" +
                                    "没确认生效")
                        }
                    }
                }
            }
            else -> {
                if (svc != null) {
                    val lines = svc.screenText()
                    if (lines.isNotEmpty()) ToolResult(true,
                        "当前屏幕：\n" + lines.joinToString("\n"))
                    else ToolResult(false, "当前屏幕读不到文字")
                } else {
                    val (nodes, textTruncated) = dumpNodes(ctx)
                    val all = nodes.map { it.first }.distinct()
                    when {
                        all.isNotEmpty() -> {
                            val shown = all.take(80)
                            val note = when {
                                all.size > 80 ->
                                    "\n…（屏幕文字太多，只显示前 80 条，" +
                                        "共 ${all.size} 条）"
                                textTruncated ->
                                    "\n…（有文字太长，已截断显示）"
                                else -> ""
                            }
                            ToolResult(true, "当前屏幕：\n" +
                                shown.joinToString("\n") + note)
                        }
                        ChannelPolicy.bestShellChannel() == null ->
                            noChannel()
                        else -> ToolResult(false, "当前屏幕读不到文字")
                    }
                }
            }
        }
    }
}

fun defaultTools(): List<Tool> =
    listOf(OpenAppTool(), AppOperateTool(), ReminderTool(), ScreenTool(),
        CapabilityListTool())

/**
 * 全局工具串行锁：队列、单工具直达、通话、唤醒窗、工作流共用。
 * 以前只有多工具队列上锁，单工具路径绕过它，主聊天删文件时
 * 通话/唤醒窗还能同时写同一文件互相打架。现在所有真执行都进
 * 同一把公平锁；队列整段持锁防多件被别的任务插队，队列内每件
 * runToolSafely 重入同一把锁不自锁。支付确认暂停时队列释放锁，
 * 确认期间别的工具能跑，确认后续跑重新排队。
 */
internal val toolExecutionLock = ReentrantLock(true)

private const val MAX_TOOL_RESULT_CHARS = 24000
private val GENERATED_MEDIA_MARKER_RE =
    Regex("\\[生成(图片|视频)：[^\\]]+\\]")

/**
 * 工具结果统一收口：空白成功不算成功（没证据办成，不许界面再
 * 补一句「办好了」假报）；超长结果限长并明说，生成图片/视频
 * 标记在文末，截断时保留标记，气泡仍能打开成品。
 */
internal fun normalizeToolResult(toolName: String,
                                 result: ToolResult): ToolResult {
    val text = result.text
    if (text.isBlank()) return ToolResult(false,
        if (result.ok) "「" + toolName + "」没有返回结果，没确认办成"
        else "「" + toolName + "」没办成，也没说明原因")
    if (text.length <= MAX_TOOL_RESULT_CHARS) return result
    val marker = GENERATED_MEDIA_MARKER_RE.findAll(text)
        .lastOrNull()?.value.orEmpty()
    val keep = (MAX_TOOL_RESULT_CHARS - marker.length - 40)
        .coerceAtLeast(1000)
    return ToolResult(result.ok, text.take(keep) +
        "\n…（结果太长，只显示前 " + keep + " 字，共 " +
        text.length + " 字）" +
        if (marker.isEmpty() || marker in text.take(keep)) ""
        else "\n" + marker)
}

/** 读屏/截屏类工具：截图排除名单命中时硬拦。 */
private val CAPTURE_TOOLS = setOf(
    "screen", "screenshot_save", "screen_elements")

private fun toolPrecheck(t: Tool, token: Long,
                         ctx: Context? = null,
                         text: String = ""): ToolResult? = when {
    RestoreGate.isRestoring ->
        ToolResult(false, RestoreGate.BLOCKED_TEXT)
    // 演练/指导模式硬闸（Freefall 三档）：只读+模式开关放行。
    // screen_elements 能点编号，不再额外放行（审计清理）
    ctx != null && FreefallLogic.modeRefusal(
        FreefallState.mode(ctx), t.nameEn,
        PLAN_READONLY_TOOLS, text) != null ->
        ToolResult(false, FreefallLogic.modeRefusal(
            FreefallState.mode(ctx), t.nameEn,
            PLAN_READONLY_TOOLS, text)!!)
    // 截图排除：名单里的应用在前台时不读屏不截屏
    ctx != null && t.nameEn in CAPTURE_TOOLS &&
        FreefallState.isCaptureExcluded(
            ctx, ApAccessibilityService.lastPackage) ->
        ToolResult(false, "当前应用在截图排除名单里，未读屏未截屏。" +
            "要截先说「取消截图排除」或切到别的应用")
    // 计划模式硬闸：只读工具放行，写工具一律拦（AP1 计划模式）
    ctx != null && planModeRefusal(ctx, t.nameEn, text) != null ->
        ToolResult(false, planModeRefusal(ctx, t.nameEn, text)!!)
    t.risk == Risk.BLOCK ->
        ToolResult(false, "「${t.name}」属于禁止操作，Aperio 不执行")
    Stop.isStopped(token) ->
        ToolResult(false, "已停止，「${t.name}」没办成")
    !t.available() ->
        ToolResult(false, "「${t.name}」当前不可用，没办成")
    // 分级熔断：同一写工具连败 3 次短暂熔断 30 秒，明说剩余秒数；
    // 只读工具不熔断；不关插件、不动开关，到期自动恢复
    ToolCircuitBreaker.openSecondsLeft(t.nameEn) > 0 ->
        ToolResult(false, "「${t.name}」刚连续失败几次，先缓 " +
            ToolCircuitBreaker.openSecondsLeft(t.nameEn) +
            " 秒再试，没办成；插件没被关掉")
    // 健康探针：真依赖操作通道的工具，通道全掉提前明说+恢复入口，
    // 不跑进去静默失败；本地工具不拦
    ctx != null && com.xlm.aperiolite.core.HealthProbe
        .needsChannel(t.nameEn) &&
        !com.xlm.aperiolite.core.HealthProbe.probe(ctx).channelReady ->
        ToolResult(false, "「${t.name}」需要操作通道，没办成。" +
            com.xlm.aperiolite.core.HealthProbe.probe(ctx)
                .recoveryHint())
    else -> null
}

/**
 * 回执核实收口（ReceiptCheck 接执行层）：录入/导入/外装
 * 插件报成功但结果明说失败/未登记/等待回执时，不许按
 * 成功上报（假报成功）；明确失败字样优先于成功字样。
 * 普通工具/已核实/无明确标记的结果原样，不把「已完成」
 * 这类正常成功误判成未确认。
 */
internal fun receiptGate(toolNameEn: String, toolName: String,
                         result: ToolResult): ToolResult {
    if (!result.ok ||
        !com.xlm.aperiolite.core.RepeatRunGuard
            .guardApplies(toolNameEn)) return result
    val verdict = com.xlm.aperiolite.core.ReceiptCheck
        .verify(result.text)
    val pendingMarked = listOf("等待回执", "待确认",
        "处理中", "pending").any {
        it in result.text.lowercase() }
    return when {
        verdict == com.xlm.aperiolite.core.ReceiptVerdict
            .FAILED -> ToolResult(false, result.text + "\n" +
            com.xlm.aperiolite.core.ReceiptCheck.userText(
                toolName,
                com.xlm.aperiolite.core.ReceiptVerdict.FAILED))
        verdict == com.xlm.aperiolite.core.ReceiptVerdict
            .UNVERIFIED && pendingMarked ->
            ToolResult(false, result.text + "\n" +
                com.xlm.aperiolite.core.ReceiptCheck.userText(
                    toolName,
                    com.xlm.aperiolite.core.ReceiptVerdict
                        .UNVERIFIED))
        else -> result
    }
}

/**
 * 工具执行统一入口（最后一道闸，界面漏判也不真执行）：
 * 禁止级拒绝、当前不可用拒绝、令牌已作废拒绝、全局串行执行。
 * [token] 必传：任务开始时 Stop.token() 领的令牌，一路传到执行。
 * 不能在执行那一刻现领——旧任务排队/等确认期间用户停了又发
 * 新任务（stop 推进代次），现领会让旧工具顶着新令牌「复活」。
 * 排队等锁期间被停止/恢复立刻明说未执行，不傻等前一个跑完；
 * 拿到锁后再复查一遍状态。执行线程绑这个令牌，工具内部
 * Stop.shouldAbort() 自查；嵌套执行恢复外层令牌不串任务。
 * 执行后复查：期间被停/被新任务取代，结果作废不采用
 * （已发生的副作用不假装没发生，只明说结果不算数）。
 * 任何异常都变成明说的失败，不闪退。
 */
fun runToolSafely(tool: Tool, ctx: Context, text: String,
                  token: Long): ToolResult =
    runToolSafelyTyped(tool, ctx,
        ToolCallRequest(tool.safe().nameEn,
            ToolArgs.EMPTY, text, token), token).toLegacy()

/**
 * 强类型执行入口：与 [runToolSafely] 同一内核、同一
 * 闸门，区别只是参数带强类型字段、结果是四态。
 * 队列/新调用方走这里；旧调用方走文本版，结果
 * 文案逐字一致。
 */
fun runToolSafelyTyped(tool: Tool, ctx: Context,
                       call: ToolCallRequest,
                       token: Long): ToolOutcome {
    val t = tool.safe()
    val text = call.legacyText
    // 预检拒绝与执行失败分开定性：没执行不算失败，
    // 已停止归 Cancelled 不喂熔断（见 ToolOutcome）
    fun precheckOutcome(r: ToolResult): ToolOutcome = when {
        r.text.startsWith("已停止") ->
            ToolOutcome.Cancelled(r.text)
        else -> ToolOutcome.Refused(r.text)
    }
    toolPrecheck(t, token, ctx, text)?.let {
        return precheckOutcome(it)
    }
    var locked = false
    var waitedMs = 0L
    var waitingNotified = false
    while (!locked) {
        if (Stop.isStopped(token))
            return ToolOutcome.Cancelled(
                "已停止，「${t.name}」没办成")
        if (RestoreGate.isRestoring)
            return ToolOutcome.Refused(RestoreGate.BLOCKED_TEXT)
        locked = try {
            toolExecutionLock.tryLock(100, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return ToolOutcome.Cancelled(
                "已停止，「${t.name}」没办成")
        }
        if (!locked) {
            waitedMs += 100
            // 前面有长工具在跑时明说排队，不让用户对着「正在做」猜卡死
            if (!waitingNotified && waitedMs >= 1000) {
                waitingNotified = true
                com.xlm.aperiolite.core.ToolProgress.report(
                    "前面还有工具在执行，「" + t.name + "」排队中…")
            }
        }
    }
    val previousToken = Stop.boundToken()
    try {
        // 等锁期间状态可能变了，拿到锁再查一遍才真执行
        toolPrecheck(t, token, ctx, text)?.let {
            return precheckOutcome(it)
        }
        Stop.bindToken(token)
        // 幂等（Idempotency 接执行层）：同一件写操作进行中
        // 不并发重跑（嵌套/重试撞车），录入/导入类刚成功过
        // 不重跑防重复录入；普通写操作刚办成再办是用户真
        // 要的（再删一次），只拦进行中不拦刚成功。
        val guardRepeat = com.xlm.aperiolite.core
            .RepeatRunGuard.guardApplies(t.nameEn)
        val changesData = com.xlm.aperiolite.core
            .RepeatRunGuard.changesRealData(t.nameEn)
        val dedupeKey = com.xlm.aperiolite.core.Idempotency
            .keyForText(t.nameEn, text)
        if (guardRepeat && com.xlm.aperiolite.core
                .RepeatRunGuard.justSucceeded(dedupeKey))
            return ToolOutcome.Success(
                "「" + t.name + "」刚已经办过同一件，不重复执行")
        val idemBegun = changesData &&
            com.xlm.aperiolite.core.Idempotency.tryBegin(
                dedupeKey, blockIfJustSucceeded = guardRepeat)
        if (changesData && !idemBegun)
            return ToolOutcome.Success(
                "「" + t.name + "」同一件正在办，不重复执行")
        var idemOk = false
        try {
        // 检查点 journal：写类工具执行前留 before 镜像并
        // 记轮次（轮次号=Stop 令牌），「撤销整轮」按它回滚；
        // journal 失败不拦执行，原因记进 journal 明说
        val checkpointSeq = CheckpointJournal.before(
            ctx, t, text, token)
        val runStart = System.currentTimeMillis()
        com.xlm.aperiolite.core.ToolProgress.begin(token, t.name)
        val outcome = try {
            t.runTyped(ctx, call.copy(
                nameEn = t.nameEn, stopToken = token))
        } catch (e: OutOfMemoryError) {
            throw e
        } catch (e: Throwable) {
            // runTyped 本应由 SafeTool 兜底；这里再兜一层，
            // 异常分类口径与旧 run 路径完全一致
            AppLog.log("工具异常", t.nameEn + " " +
                e.javaClass.simpleName)
            if (Stop.isStopped(token))
                ToolOutcome.Cancelled(
                    "已停止，「${t.name}」未完成")
            else ToolOutcome.fromLegacy(ToolResult(false,
                com.xlm.aperiolite.core.ErrorAsData.from(
                    t.name,
                    (e.message ?: e.javaClass.simpleName),
                    changesData).userText), t.name, changesData)
        }
        val r = try {
            outcome.toLegacy()
        } catch (e: OutOfMemoryError) {
            throw e
        } catch (e: Throwable) {
            // 错误当数据（ErrorAsData）：异常分类成能不能
            // 重试/要不要先核对，给用户说人话的卡点，不把
            // 异常原文/堆栈丢给用户，也不假报成功
            AppLog.log("工具异常", t.nameEn + " " +
                e.javaClass.simpleName)
            if (Stop.isStopped(token))
                ToolResult(false, "已停止，「${t.name}」未完成")
            else ToolResult(false,
                com.xlm.aperiolite.core.ErrorAsData.from(
                    t.name,
                    (e.message ?: e.javaClass.simpleName),
                    changesData).userText)
        }
        // 动作耗时账（Freefall 六时钟的本机版）：排队/执行分开记
        ToolTiming.record(t.name, waitedMs,
            System.currentTimeMillis() - runStart, r.ok)
        AppLog.log("耗时", FreefallLogic.formatTiming(t.name, waitedMs,
            System.currentTimeMillis() - runStart, r.ok))
        CheckpointJournal.after(ctx, token, checkpointSeq,
            r.ok && !Stop.isStopped(token))
        // 执行后复查作废：跑的过程中被停/被取代，结果不采用、
        // 不喂回模型、不记成功；副作用可能已发生，明说不假装撤销
        if (Stop.isStopped(token)) {
            // 被停止不算工具失败，不喂熔断
            com.xlm.aperiolite.core.ToolProgress.finish(
                token, t.name, ok = false,
                "已停止，「${t.name}」结果已作废，未采用",
                cancelled = true)
            return ToolOutcome.Cancelled(
                "已停止，「${t.name}」结果已作废，未采用")
        }
        val normalized = receiptGate(t.nameEn, t.name,
            normalizeToolResult(t.name, r))
        idemOk = normalized.ok
        // 外部内容污染标记：读了网页/屏幕/文件后 10 分钟内，
        // 模型队列的发送/删除要先确认（见 ExternalTaint）
        if (normalized.ok) {
            ExternalTaint.mark(t.nameEn)
            // 刚办成的工具留进下一轮短名单（JustUsedTools，多轮不断链）
            com.xlm.aperiolite.core.JustUsedTools
                .rememberSuccess(listOf(t.nameEn))
            com.xlm.aperiolite.core.JustUsedTools.persist(ctx)
            // 成功结果登记为下一件的素材（路径/上一轮结果），
            // 缺参时代码补并回显来源，不让模型编路径
            com.xlm.aperiolite.core.TurnMaterialStore
                .recordOutput(normalized.text)
        }
        ToolCircuitBreaker.record(t.nameEn, normalized.ok,
            ToolRiskLevels.levelOf(t) == ToolRiskLevel.READ)
        com.xlm.aperiolite.core.ToolProgress.finish(
            token, t.name, normalized.ok, normalized.text)
        // 强类型结果保留工具给的错误码/结构化数据；
        // 文本经统一收口（限长/回执闸）后与旧路逐字
        // 一致，收口把成功翻成失败时按失败重新定性
        return when {
            normalized.ok && outcome is ToolOutcome.Success ->
                outcome.copy(text = normalized.text)
            normalized.ok ->
                ToolOutcome.Success(normalized.text)
            outcome is ToolOutcome.Failure &&
                normalized.text == outcome.text -> outcome
            else -> ToolOutcome.fromLegacy(
                normalized, t.name, changesData)
        }
        } finally {
            // 幂等收尾：成功记账防重复录入，失败清进行中
            // 标记可重试；被停止作废的 return 也走这里
            if (idemBegun) com.xlm.aperiolite.core.Idempotency
                .finish(dedupeKey, idemOk)
        }
    } finally {
        Stop.restoreBound(previousToken)
        toolExecutionLock.unlock()
    }
}

/**
 * 兼容旧调用方：现领令牌只能防「执行前已停止」，防不住排队
 * 期间停了又发新任务的复活。新代码一律用带 token 的版本。
 */
@Deprecated("传任务开始时领的 Stop 令牌，用 runToolSafely(tool, ctx, text, token)")
fun runToolSafely(tool: Tool, ctx: Context, text: String): ToolResult =
    runToolSafely(tool, ctx, text, Stop.token())
