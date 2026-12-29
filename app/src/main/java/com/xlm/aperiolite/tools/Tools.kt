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
import java.util.concurrent.locks.Lock
import java.util.concurrent.locks.ReentrantReadWriteLock

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexTools1 by lazy { Regex(""""submit"\s*:\s*true""") }
private val cachedRegexTools2 by lazy { Regex("\\s+") }
private val cachedRegexTools3 by lazy { Regex("[0-9一二三四五六七八九十]+\\s*(点|:)") }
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
// 这类只认付款终点短语，不认普通提及。2026-12-24 融合
// 核查补漏：app_operate 点「确认付款/立即购买」、
// http_tools 发下单请求、ssh_remote 远程下单、script_*
// 脚本里点付款，此前全不在闸内，模型一句话就能办
private val PAYMENT_FINAL_TOOLS = setOf(
    "screen", "ui_operate", "screen_elements", "terminal",
    "terminal_session", "root_cmd", "shizuku_cmd", "linux_env",
    "app_operate", "http_tools", "ssh_remote")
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
    if (!prefixGated && nameEn !in PAYMENT_FINAL_TOOLS &&
        !nameEn.startsWith("script_"))
        return false
    if (PAYMENT_CONFIRMED_MARKER in arg ||
        "（确认付款）" in arg || "(确认付款)" in arg) return false
    val lower = arg.lowercase()
    // 终点短语认空格变体：「网页点击 付款」「确认 付款」
    // 与无空格同义，旧版只认连写会漏掉付款最后一下确认
    // （三例外之一，不能因排版放行）。英文短语原样认，
    // 去空格版另认 paynow 这类连写。
    val compact = lower.filterNot { it.isWhitespace() }
    fun hasPhrase(p: String): Boolean =
        p in lower || p.replace(" ", "") in compact
    // 强终点（确认付款/提交订单…）无条件确认；弱终点
    // （点击支付）碰到查询词是看信息不是付款：
    // 「点击支付方式」「点击购买记录」不弹
    val strongFinal = listOf("确认付款", "确认支付", "去支付",
        "立即购买", "提交订单", "确认订单", "发红包",
        "pay now", "checkout", "place order", "buy now",
        "confirm payment")
    if (strongFinal.any { hasPhrase(it) }) return true
    if (PAYMENT_QUERY_WORDS.any { it in lower }) return false
    if (PAYMENT_FINAL_PHRASES.any { hasPhrase(it) }) return true
    if (!prefixGated) return false
    // 删限制：订阅/充值/购买等弱词不再弹确认，只认终点短语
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

/**
 * 用户亲手确认后真执行的入参（2026-12-24 融合核查补
 * 接线）：记批准记忆（同类同范围模型重试不再弹）+
 * 付款件带确认标记进工具（browser_/pc_/mcp_ 工具内
 * 会复查付款闸并剥标记，不带标记点了确认也办不了——
 * 主聊天单件、直控确认此前都漏带）。点击/命令类
 * （app_operate/终端/脚本）不带标记，免污染点击目标/
 * 命令文本，它们的确认靠调用方 confirmed 状态本身。
 * 所有确认后执行路统一走这里，不再各路各拼一套。
 */
fun confirmedArgAfterUserConfirm(nameEn: String,
                                 arg: String): String {
    ExternalTaint.approveTool(nameEn, arg)
    return if (paymentConfirmNeeded(nameEn, arg) &&
        PAYMENT_GATED_PREFIXES.any { nameEn.startsWith(it) })
        arg + "\n" + PAYMENT_CONFIRMED_MARKER
    else arg
}

fun gateDecision(tool: Tool): GateDecision =
    gateDecision(tool, "")

/** 带参数版闸门：队列/工作流用这个，付款关键词不漏。 */
fun gateDecision(tool: Tool, arg: String): GateDecision =
    gateDecisionWithReason(tool, arg).first

/**
 * 执行闸门统一走 PermissionBoundary，底层仍由
 * ModelFirstGate 执行用户定死的三例外：
 * 毁系统拒绝 > 付款最后一下确认 > 外部内容触发的
 * 发送/删除确认，其余一律直达不设门槛。事实由这里按
 * 真判定组装（Risk.BLOCK / paymentConfirmNeeded /
 * ExternalTaint），统一裁决不再由各入口重复实现。
 * 返回 (判定, 确认原因)，
 * 原因 "payment"/"injection" 给界面文案分开说。
 * [userText]/[tainted] 只队列路径传（模型调用才有注入
 * 判定）；直达是用户原话本人指令，不传=不进注入确认。
 */
fun gateDecisionWithReason(tool: Tool, arg: String,
                           userText: String = "",
                           tainted: Boolean = false):
        Pair<GateDecision, String> {
    val t = tool.safe()
    // 记用户原话推进任务代次+删/发意图：补充/追问承接句
    // 靠它免弹，完整新指令则开新任务、旧污染/确认作废
    // （确认绑任务+参数范围，不再全局时间窗）；判定统一
    // 走 needsConfirm（本人指令/承接/已确认同范围都免弹，
    // 真外部注入与超范围扩张照样弹），不在这里拼第二套
    if (userText.isNotBlank())
        ExternalTaint.noteUserIntent(userText)
    // 队列带进来的 tainted 可能是上一任务残留：代次对不上
    // 就作废，新任务没读外部内容不许被旧污染串扰
    val effectiveTainted = ExternalTaint.effectiveTaint(tainted)
    // 用户已取消过同类同范围确认：模型loop重试不再弹也不
    // 执行，明说已取消。不再以污染标记为前置——取消后
    // 重试那一轮 tainted 可能没带上（队列重组/新一轮
    // 没读外部内容），取消记忆照样拦（2026-12-24 融合
    // 核查：取消后不弹不执行）。直达本人指令不传
    // userText，不受影响；本人重新明说删/发已在
    // noteUserIntent 解除取消，userOwnsAction 也放行
    if (userText.isNotBlank() && ExternalTaint.isDeclined(
            t.nameEn, arg, userText))
        return GateDecision.REFUSED to "declined"
    // 邮件外发即使来自用户本人明确指令，也必须经过独立确认；
    // 不把「用户说了发送」等同于「用户已确认最终收件人/主题/正文」。
    // 确认通过后 confirmedArgAfterUserConfirm 会记住同范围批准，
    // 第二次进入闸门才放行。
    val sensitiveMailWrite = t.nameEn in setOf(
        "gmail_send_message", "outlook_send_message")
    val mailNeedsConfirm = sensitiveMailWrite &&
        ExternalTaint.needsConfirm(
            t.nameEn, arg, "", tainted = true)
    // 主界面/悬浮窗模型工具与远程直控共用同一裁决器；
    // 这里仍由原判定器组装事实，避免改动污染/邮件/付款语义。
    val sendOrDelete = mailNeedsConfirm ||
        ExternalTaint.needsConfirm(
            t.nameEn, arg, userText, effectiveTainted)
    val decision = com.xlm.aperiolite.core.PermissionBoundary.decide(
        source = when {
            effectiveTainted || mailNeedsConfirm ->
                com.xlm.aperiolite.core.RequestSource.EXTERNAL_CONTENT
            com.xlm.aperiolite.core.PluginRegistry.isRegisteredTool(t.nameEn) ->
                com.xlm.aperiolite.core.RequestSource.PLUGIN
            else -> com.xlm.aperiolite.core.RequestSource.MODEL
        },
        facts = com.xlm.aperiolite.core.BoundaryFacts(
            destroysSystem = t.risk == Risk.BLOCK,
            paymentFinalStep = paymentConfirmNeeded(t, arg),
            sendOrDelete = sendOrDelete
        )
    )
    return when (decision) {
        is com.xlm.aperiolite.core.BoundaryDecision.Refuse ->
            GateDecision.REFUSED to ""
        is com.xlm.aperiolite.core.BoundaryDecision.Confirm ->
            GateDecision.NEED_CONFIRM to decision.reason
        com.xlm.aperiolite.core.BoundaryDecision.Allow ->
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
        // 空形状带空格同口径当空（"[ ]"/"{ }"/"[ null ]"）：
        // 只认无空格写法时 args="[ ]" 会把 "[ ]" 当指令文本
        // 塞给工具，空参退不回原话（同类漏网，2026-12-24）
        is String -> if (v.filterNot { it.isWhitespace() } in
            listOf("null", "{}", "[]", "[null]")) "" else v
        // 空对象/空数组与字符串 "{}"/"[]" 同口径当空：
        // 否则 args="[]" 包出的 steps=[] 会被当真结构化字段
        // 拼进指令尾巴（steps：[]），空参退不回原话；
        // 数组里只有 null/空串/空对象同样是空参
        is JSONObject -> if (v.length() == 0) "" else v.toString()
        is JSONArray -> if (v.length() == 0 ||
            (0 until v.length()).all { i ->
                val e = v.opt(i)
                e == null || e === JSONObject.NULL ||
                    (e is String && e.isBlank()) ||
                    (e is JSONObject && e.length() == 0) ||
                    (e is JSONArray && e.length() == 0)
            }) "" else v.toString()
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
    // 复合句后件是真任务不算问清单：「用什么工具打开
    // 微信」「有什么工具能打开微信」只回清单会吞掉
    // 打开微信；「你能做什么菜」是问做菜不是问功能
    if (listOf("打开", "发送", "发给", "删除", "删掉", "生成",
            "播放", "填入", "录入", "登记", "搜索", "保存")
            .any { a -> a in s && s.indexOf(a) > 2 } &&
        listOf("工具", "功能", "本事").any { it in s })
        return false
    if (listOf("你能做什么", "你能干什么", "你会什么",
            "你会干什么", "能干什么").any { ph ->
            s.contains(ph) && s.substringAfter(ph)
                .trim('吗', '？', '?', '。', ' ', '呢')
                .let { tail -> tail.isNotEmpty() &&
                    tail !in listOf("事", "事情", "活") } })
        return false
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
 * 直达按需启用：已启用清单没命中时，再拿默认关的低频包
 * 工具直达匹配一遍（用户说「指南针/抛硬币」这类点名
 * 意图），命中就临时启用整包并返回工具，入口照常真办，
 * 不用先去插件页手动开。没命中/没资格返回 null 落模型。
 * 否定/疑问句不进（与直达同口径，不为叫停/提问开包）。
 */
fun dormantDirectTool(text: String): Tool? {
    val t = text.trim()
    if (t.isEmpty() ||
        com.xlm.aperiolite.core.DirectRouter.isNegated(t))
        return null
    val dormant = com.xlm.aperiolite.core.PluginRegistry
        .dormantTools()
    if (dormant.isEmpty()) return null
    // 直达路由已收窄成句首白名单（防抢答），低频包工具
    // 本就不在白名单里，再走 route 永远命中不了、按需
    // 启用成死路。休眠包内单独扫 match：否定已在上面
    // 拦，疑问动作句不为提问开包（真只读查询照常），
    // 禁止级不启用；命中才整包临时启用。
    val question = com.xlm.aperiolite.core.DirectRouter
        .isDirectQuestionShape(t)
    val hit = dormant.firstOrNull { raw ->
        val tool = runCatching { raw.safe() }.getOrNull()
            ?: return@firstOrNull false
        tool.risk != Risk.BLOCK &&
            runCatching { tool.available() }
                .getOrDefault(false) &&
            !(question &&
                !com.xlm.aperiolite.core.DirectRouter
                    .isReadOnlyDirect(tool)) &&
            runCatching { tool.match(t) }.getOrDefault(false)
    } ?: return null
    return com.xlm.aperiolite.core.PluginRegistry
        .enableOnDemand(hit.safe().nameEn)
}

/**
 * 只读查询类工具：模型空参选中时可用原话/规范问法
 * 补齐真查（电量/时间这类不编数）。疑问不硬拦模型，
 * 否定叫停由 modelCallBlockReason 按动作拦。
 */
private val READ_ONLY_MODEL_TOOLS = setOf(
    "capability_list", "datetime", "system_status", "web_search",
    "github_query", "github_repositories", "github_list_issues", "github_list_pull_requests",
    "read_url", "find_file", "list_files",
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
    "clipboard_read", "resume_video", "nearby_poi",
    "train_12306", "bluetooth_devices", "wifi_info",
    "weather_query", "stock_query", "exchange_rate")

/**
 * 被否定动作词（按工具英文名归类）：用户说「不要X」
 * 只拦 X 对应的工具，不一票否决无关工具——模型是主，
 * 叫停一件不等于其余都不能办。词尽量用短语防误伤
 * （读文件认「文件」不认裸「打开」，不要打开微信不
 * 连带拦读文件）。归类不到的工具返回空：除非否定分句
 * 明说工具英文名，否则放行交模型理解。
 */
private fun negatedActionWords(toolNameEn: String): List<String> {
    val n = toolNameEn.lowercase()
    return when {
        n.contains("watermark") -> listOf("水印", "去掉")
        n.contains("delete") || n.contains("remove") ||
            n == "storage_advice" ->
            listOf("删", "清掉", "清除", "去掉", "移除")
        n == "open_app" || n.contains("launch") ->
            listOf("打开", "开启", "启动", "进")
        n.contains("send") || n.contains("share") ||
            n.contains("sms") || n.contains("mail") ->
            listOf("发", "分享", "短信", "邮件")
        n.contains("generate") || n == "video_make" ||
            n.contains("draw") ->
            listOf("生成", "画", "制作", "视频", "图片")
        n.contains("write") || n.contains("save") ||
            n.contains("note") || n.contains("doc") ||
            n.contains("ledger") || n.contains("memory") ->
            listOf("写", "保存", "存", "记", "笔记", "文档")
        n in listOf("terminal", "root_cmd", "shizuku_cmd") ||
            n.contains("shell") ->
            listOf("执行", "命令", "终端")
        n == "app_operate" || n == "screen" ||
            n.contains("click") || n.contains("scroll") ->
            listOf("点", "滑", "操作", "截屏", "截图", "看屏幕")
        n == "flashlight" -> listOf("手电", "闪光")
        n.contains("volume") -> listOf("音量", "声音")
        n.contains("brightness") ->
            listOf("亮度", "太暗", "太亮")
        n.contains("bluetooth") -> listOf("蓝牙", "耳机")
        n.contains("wifi") -> listOf("wifi", "无线")
        n.contains("media") || n.contains("play") ||
            n.contains("music") ->
            listOf("播放", "暂停", "下一首", "上一首", "音乐")
        n.contains("reminder") || n.contains("alarm") ||
            n.contains("calendar") || n.contains("todo") ->
            listOf("提醒", "闹钟", "日程", "待办")
        n.contains("translate") -> listOf("翻译")
        n.contains("search") || n.contains("query") ||
            n.contains("weather") || n.contains("stock") ->
            listOf("搜", "查", "天气", "股价")
        n.contains("download") -> listOf("下载")
        n.contains("upload") -> listOf("上传")
        n.contains("move") || n.contains("copy") ||
            n.contains("rename") || n.contains("zip") ->
            listOf("移动", "复制", "拷贝", "改名", "压缩", "解压")
        n.contains("dial") || n.contains("call") ->
            listOf("打电话", "拨打", "电话")
        n.contains("navigate") || n.contains("map") ||
            n.contains("poi") ->
            listOf("导航", "地图", "路线")
        n.contains("camera") || n.contains("photo") ||
            n.contains("screenshot") ->
            listOf("拍照", "照片", "截图", "截屏")
        n.contains("record") || n.contains("tts") ||
            n.contains("speak") ->
            listOf("录音", "朗读", "念", "读出来")
        n.contains("clipboard") ->
            listOf("剪贴板", "粘贴")
        n.contains("pay") || n.contains("buy") ||
            n.contains("order") ->
            listOf("付款", "支付", "购买", "下单")
        n.contains("install") -> listOf("安装", "卸载")
        n.contains("file") || n.contains("list_files") ->
            listOf("文件", "目录", "文件夹")
        n == "capability_list" ->
            listOf("列", "清单", "工具", "功能", "能力")
        n == "check_app" ->
            listOf("查应用", "检查应用", "装没装", "应用")
        n == "system_status" || n.contains("battery") ->
            listOf("电量", "存储", "状态")
        n == "datetime" -> listOf("几点", "时间", "日期")
        else -> emptyList()
    }
}

/**
 * 模型调用硬闸门（2026-12-24 按被否定动作匹配）：
 * 用户原话里的否定分句只拦它点名的那类动作，无关
 * 工具放行（不要打开微信时模型查天气/记笔记照办；
 * 打开微信不要删除文件时 open 放行、delete 拦；
 * 不要打开微信打开支付宝时肯定分句也说打开，放行）。
 * 内容型句首正文里的别/不要是内容不是叫停（搜索
 * 不要钱的游戏/记一下别迟到/生成不要旁白的视频）。
 * 返回拦截原因，空 = 放行。
 */
fun modelCallBlockReason(userText: String, toolNameEn: String): String {
    val t = userText.trim()
    if (t.isEmpty()) return ""
    val contentHeads = listOf(
        "记一下", "记下来", "随手记", "记个事", "备忘",
        "提醒我", "提醒一下", "翻译", "译一下", "搜索",
        "搜一下", "搜搜", "查一下", "生成", "制作",
        "画一张", "写一篇", "写个", "保存为", "存成",
        "填入", "录入", "登记", "念一下", "读一下",
        "朗读", "记账", "记一笔")
    val negClauses = com.xlm.aperiolite.core.DirectRouter
        .negatedClauses(t)
        .filterNot { c -> contentHeads.any { c.startsWith(it) } }
    if (negClauses.isNotEmpty()) {
        val aff = com.xlm.aperiolite.core.DirectRouter
            .affirmativeClauses(t).joinToString("，")
        val words = negatedActionWords(toolNameEn)
        val hit = words.any { w ->
            negClauses.any { w in it } && w !in aff }
        val named = toolNameEn.isNotBlank() &&
            negClauses.any { toolNameEn in it } &&
            toolNameEn !in aff
        if (hit || named) return "好，这件不做了"
    }
    // 疑问不硬拦模型（2026-12-24 定死）：讲解还是
    // 直接办模型结合上下文定，闸门只拦明确叫停（上）
    // 与三例外（付款/毁系统/外部注入，另层裁决）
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
 * 拦/元工具误调，与以前 null 同义；其中禁止级单独放在
 * [blockedTool]，调用方必须硬拒明说，不能再落到参数
 * 重试/不认识/回退模型。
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
    val typedArgs: ToolArgs = ToolArgs.EMPTY,
    /** 命中的禁止级工具：tool/text 保持空防误执行，
     *  调用方据此直接拒绝，不走改参重试。 */
    val blockedTool: Tool? = null) {
    val argFailed: Boolean get() =
        tool != null && text.isBlank() && issues.isNotEmpty()
    /** 给模型的精准纠错（RetryOnce 第一次）。 */
    val retryHint: String get() {
        // 先落局部变量再判空：不再对 tool 双读硬断言
        val currentTool = tool
        if (currentTool == null || !argFailed) return ""
        return com.xlm.aperiolite.core.RetryOnce.decide(
            currentTool.nameEn, currentTool.name, issues,
            alreadyRetried = false)?.modelHint.orEmpty()
    }
    /** 重试后还缺/问用户的话（RetryOnce 第二次口径）。 */
    val askText: String get() {
        val currentTool = tool
        if (currentTool == null || !argFailed) return ""
        return com.xlm.aperiolite.core.RetryOnce.decide(
            currentTool.nameEn, currentTool.name, issues,
            alreadyRetried = true)?.userText.orEmpty()
    }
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
    // 先归一认工具：禁止级必须先于否定/疑问/元误调/参数
    // 解析定性。否则原话带「禁止」会被否定闸门吞成
    // 「好，这件不做了」，空参/坏参又会被当参数问题邀请
    // 改参重试，等于让模型把禁止的事补齐再来。
    // 唯一例外是用户真问能力清单：模型乱选禁止工具时
    // 改走真清单救回，不执行被选中的禁止工具。
    val normalizedName = index.normalize(rawNameEn)
    val capabilityReroute = isCapabilityListRequest(userText) &&
        index.tool("capability_list") != null
    if (!capabilityReroute) {
        index.tool(normalizedName)
            ?.takeIf { it.risk == Risk.BLOCK }
            ?.let { return ModelCallParse(null, "",
                blockedTool = it) }
    }
    // 否定按被否定动作拦（modelCallBlockReason）：叫停
    // 一件不连带否决无关工具/按需启用；连能力清单改道
    // 也不许绕过被点名的那件
    if (userText.isNotBlank() &&
        modelCallBlockReason(userText,
            normalizedName.ifBlank {
                rawNameEn.trim().lowercase() }).isNotEmpty())
        return blocked()
    // 用户明明问工具清单，模型却乱选 screen/幻觉名时改走真清单；
    // 其余幻觉名已归一（大小写/驼峰/前缀/中文名/别名），对不上不执行。
    val nameEn = if (capabilityReroute)
        "capability_list" else normalizedName
    if (nameEn.isEmpty()) {
        // 按需启用（2026-12-24）：模型点名的工具不在已
        // 启用清单、但在默认关的低频包里，临时启用整包
        // 真办，不回「不认识的工具」让用户去插件页手动开。
        // 用户手动关过的包没资格（注册表已撤销），不复活；
        // 否定句已在上面拦掉，不会为叫停句开包。
        val dormantName = if (capabilityReroute) "" else
            ToolIndex(com.xlm.aperiolite.core.PluginRegistry
                .dormantTools()).normalize(rawNameEn)
        val dormantTool = dormantName.takeIf { it.isNotEmpty() }
            ?.let { com.xlm.aperiolite.core.PluginRegistry
                .enableOnDemand(it) }
        if (dormantTool != null) return parseModelCall(
            ToolIndex(index.tools + dormantTool),
            rawNameEn, argsJson, userText)
        return blocked()
    }
    // 否定闸门复查：疑问不硬拦模型，讲解还是直接办模型定
    if (modelCallBlockReason(userText, nameEn).isNotEmpty())
        return blocked()
    // 元工具误调硬拦：任务句调能力清单/拿原话找文件/
    // 拿追问碎片查应用，一律不执行，队列层转回原任务
    if (modelMetaMisuse(nameEn, argsJson, userText))
        return blocked()
    // 说「闹钟」不触发任何东西：模型想转成内部提醒也硬拦，不靠描述软约束
    if (nameEn == "set_reminder" && "闹钟" in userText &&
        listOf("关闹钟", "关闭闹钟", "取消闹钟", "删闹钟",
            "提醒我关", "提醒我取消").none { it in userText })
        return blocked()
    // 休眠候选只有被模型明确选中才临时启用；手动关闭包
    // 不在 on-demand 资格内，不能借模型调用绕过用户开关。
    val tool = com.xlm.aperiolite.core.PluginRegistry
        .enableOnDemand(nameEn) ?: index.tool(nameEn)
        ?: return blocked()
    // 参数上限与流式层同级放宽（2026-12-24：原 65536
    // 截断会把长文档/代码参数拦腰砍还不说）：20 万字
    // 内原样解析，超了才限长防异常返回拖垮解析。
    val boundedArgs = if (argsJson.length > 200000)
        argsJson.take(200000) else argsJson
    val parsedArgs = try { JSONObject(boundedArgs) } catch (_: Exception) {
        // arguments 不是 JSON 对象（纯文本/带引号字符串/
        // 数组）：包成 text 不整段丢失，模型明明给了内容
        val raw = boundedArgs.trim()
        when {
            raw.isEmpty() || raw == "{}" || raw == "null" ->
                JSONObject()
            raw.startsWith("[") -> JSONObject()
                .put("steps", runCatching {
                    org.json.JSONArray(raw) }.getOrNull()
                    ?: raw)
                .put("text", raw)
            raw.startsWith("\"") -> JSONObject().put("text",
                runCatching {
                    org.json.JSONTokener(raw).nextValue()
                        .toString() }.getOrDefault(raw))
            else -> JSONObject().put("text", raw)
        }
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
    // 参数对象里所有字段都空（{"text":""}/{"text":null}/
    // args="[]" 包出的 {"steps":[],"text":"[]"}）本质是
    // 空参：不把整段 JSON 当指令文本塞给工具，退回原话
    // 兜底；带真结构化字段的插件参数原文直通不受影响
    // （真值 cleanToolString 不为空，不会被误判空参）。
    // 只看模型原参判空参：代码注入的默认值/补的路径
    // 不算模型给了指令，免得 {} 被默认值撑成一段 JSON
    // 当指令文本、原话兜底反而走不了
    val onlyBlankTextKeys = aRaw.length() > 0 &&
        aRaw.keys().asSequence().all { key ->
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
            key + "：" + clean(a.cleanToolString(key), 2000)
        } + "）"
    // 多个文本字段合并：text 是空动作词（生成文档/搜索）
    // 而 content/query/description 才是真内容时不静默丢
    val mergedModelText = MODEL_ARG_TEXT_KEYS
        .map { a.cleanToolString(it).trim() }
        .filter { it.isNotEmpty() }.distinct()
        .let { vals ->
            if (vals.size <= 1) vals.firstOrNull().orEmpty()
            else vals.sortedByDescending { it.length }
                .joinToString(" ")
        }
    // 结构化字段没 text：用原话+字段合成指令，不把
    // JSON 原文塞给工具（记账 amount/item 等）
    val structuredText = if (extraKeys.isEmpty()) ""
        else clean(userText, 4000).ifEmpty {
            extraKeys.joinToString(" ") {
                clean(a.cleanToolString(it), 2000) } } +
            extraSuffix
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
            val offset = a.optInt("day_offset", -1)
            // 日期偏移超范围不默默当今天，识别不了就明说未执行
            if (hour !in 0..23 || minute !in 0..59 ||
                offset !in 0..366) return argFail(listOf(
                com.xlm.aperiolite.core.ArgIssue(
                    when {
                        hour !in 0..23 -> "hour"
                        minute !in 0..59 -> "minute"
                        else -> "day_offset"
                    }, "out_of_range",
                    "hour 0到23、minute 0到59、" +
                        "day_offset 0到366（超过一年不支持）")))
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
            val label = listOf("label", "title", "text", "content", "thing")
                .firstNotNullOfOrNull {
                    clean(a.cleanToolString(it), 60)
                        .takeIf { v -> v.isNotEmpty() }
                }.orEmpty()
            // 模型已经给出结构化时间，直接传数字；事项只作备注，
            // 绝不再拼回自然语言交给 parseAlarm 二次猜测。
            "\u0001AP2_REMINDER_JSON:" + JSONObject()
                .put("hour", hour).put("minute", minute)
                .put("day_offset", offset).put("repeat", repeatWord)
                .put("label", label).toString()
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
                    clean(a.cleanToolString(it), 2000)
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
            else boundedArgs.trim()).take(100000)
        else if (extraKeys.isNotEmpty() &&
            listOf("script_", "mcp_", "pc_").any {
                nameEn.startsWith(it) })
            // org.json 会把 / 转义成 \/，路径/URI 认不出来，
            // 还原斜杠再交插件（补参的 content:// 曾因此丢）
            a.toString().replace("\\/", "/").take(100000)
        else if (nameEn in MULTILINE_TEXT_TOOLS)
            // 写文档/文件/随手记/剪贴板/改 Office 这类内容工具：
            // 保留换行和格式，不压平不静默截断（上限 10 万字）
            mergedModelText.take(100000)
                .takeIf { it.isNotEmpty() }
                ?.plus(extraSuffix)
                ?: rawArgsFallback.trim().take(100000)
                    .takeUnless { it.isEmpty() || it == "{}" || it == "[]" || it == "null" }
                // 空参退回原话的前提：原话真命中这个工具的触发说法。
                // 否定/疑问已在上面硬拦；原话跟工具无关时不拿它当
                // 指令硬塞（模型空参乱调删文件这类直接未执行）。
                ?: clean(userText, 100000)
                    .takeIf { it.isNotEmpty() &&
                        (tool.match(it) ||
                            nameEn in EMPTY_ARG_USER_TEXT_TOOLS) }
                    .orEmpty()
        else mergedModelText.take(100000)
            .takeIf { it.isNotEmpty() }
            ?.plus(extraSuffix)
            ?: structuredText.takeIf { it.isNotEmpty() }
            // 空参数/{} 不是不认识：原话真命中触发说法才退回原话
            // 让工具自己解析，不把 "{}" 当指令塞给工具；原话是
            // 否定/疑问/无关闲聊时不退回，宁可明说未执行。
            // 内容型工具例外：模型已选定、原话就是内容本身
            // （画面提示词不含触发词），全文作 text，不再
            // 反复报参数没给清（2026-12-21 MiniMax 实测）。
            ?: rawArgsFallback.trim().take(100000)
                .takeUnless { it.isEmpty() || it == "{}" || it == "[]" || it == "null" }
            ?: userText.trim().take(100000)
                .takeIf {
                    it.isNotEmpty() &&
                        (tool.match(it) ||
                            nameEn in EMPTY_ARG_USER_TEXT_TOOLS ||
                            nameEn in READ_ONLY_MODEL_TOOLS)
                }
                ?.let {
                    if (nameEn in EMPTY_ARG_USER_TEXT_TOOLS) it
                    else clean(it, 100000)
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
    // 模型填英文动作词（on/add/navigate）工具认不出：
    // 原话已说清就用原话，不报还差内容
    if (text.trim().lowercase() in listOf("on", "off",
            "add", "navigate", "open", "close", "play",
            "pause", "delete", "search", "turn_on",
            "turn_off", "start", "stop") &&
        userText.isNotBlank() &&
        (tool.match(userText.trim()) ||
            com.xlm.aperiolite.core.ArgGapFill
                .isNoArgSwitch(nameEn)))
        text = clean(userText, 500)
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
        val capabilitySummary = com.xlm.aperiolite.core.CapabilityHub
            .statusSummary(ctx)
        val dormantCount = com.xlm.aperiolite.core
            .PluginRegistry.dormantTools().size
        val dormantNote = if (dormantCount > 0)
            "\n另有 " + dormantCount + " 个低频工具默认关着" +
                "省清单，直接说要用哪个（如「指南针」）" +
                "我会临时启用真办，不用去插件页手动开。"
        else ""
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
                summary + "\n" + capabilitySummary +
                    pluginNote + dormantNote)
        }
        return ToolResult(registerError == null,
            head + "\n核心工具：\n" + nameLines(core) +
            (if (plugins.isEmpty()) "" else
                "\n插件工具：\n" + nameLines(plugins)) +
            "\n" + capabilitySummary +
            pluginNote + dormantNote +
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
            "\"description\":\"要对当前屏幕做的事，自然话写清即可，如读屏、点某个按钮、返回、回桌面、开虚拟屏；不填默认读当前屏幕\"}}}"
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
 * 全局工具执行锁：队列、单工具直达、通话、唤醒窗、工作流共用。
 * 以前只有多工具队列上锁，单工具路径绕过它，主聊天删文件时
 * 通话/唤醒窗还能同时写同一文件互相打架。现在所有真执行都进
 * 同一把公平读写锁：纯只读工具拿读锁可并发（查电量、读文件
 * 不必排队等前面的长查询），写/导航/危险一律写锁独占；含写件的队列
 * 整段持写锁防多件被别的任务插队，全只读队列整段持读锁。支付确认暂停时队列释放锁，
 * 确认期间别的工具能跑，确认后续跑重新排队。
 */
internal val toolExecutionRwLock = ReentrantReadWriteLock(true)

/**
 * 写锁本体，保留旧名兼容 ToolQueue 整段持锁（tryLock/holdCount/
 * unlock 语义不变）：含写件的队列多件打包执行按写锁独占，
 * 不因混了只读件就放别的任务插队；全只读队列走读锁。
 */
internal val toolExecutionLock: ReentrantReadWriteLock.WriteLock =
    toolExecutionRwLock.writeLock()

/** 读锁本体：全只读队列整段持它，与别的只读并发，
 *  不再整段占写锁把外来只读堵在队列后面。 */
internal val toolExecutionReadLock: ReentrantReadWriteLock.ReadLock =
    toolExecutionRwLock.readLock()

/**
 * 纯只读判定唯一口径（单工具选锁/队列选锁共用，防两处
 * 漂移）：分级 READ 且不改真数据，双保险任一说写就按写。
 */
internal fun isPureReadTool(tool: Tool): Boolean {
    val t = tool.safe()
    return ToolRiskLevels.levelOf(t) == ToolRiskLevel.READ &&
        !com.xlm.aperiolite.core.RepeatRunGuard
            .changesRealData(t.nameEn)
}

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

/** 喂模型的结果默认上限：与给用户看的 24000 同级
 *  （2026-12-24 原 6000 把模型要接着办的中间结果砍掉，
 *  loop 里看不全只能瞎猜/重查）。 */
internal const val MAX_MODEL_TOOL_RESULT_CHARS = 24000

/**
 * 工具结果喂模型前压缩：超长保留头（结论/开头）+尾（结尾/
 * 生成标记常在文末），中间省略并明说省了多少字，不让模型
 * 以为看全了。生成图片/视频标记不管落在头、尾还是被省略的
 * 中间都保留（气泡/后续轮次靠它打开成品）。短文本原样。
 * 只压喂模型的那份，给用户看的走 [normalizeToolResult] 不动。
 */
internal fun compactResultForModel(text: String,
        maxChars: Int = MAX_MODEL_TOOL_RESULT_CHARS): String {
    val limit = maxChars.coerceAtLeast(200)
    if (text.length <= limit) return text
    val marker = GENERATED_MEDIA_MARKER_RE.findAll(text)
        .lastOrNull()?.value.orEmpty()
    // 省略说明与标记先占预算（数字位数预留 12），总长不超上限
    val noteReserve = 48
    val markerReserve = if (marker.isEmpty()) 0 else marker.length + 1
    val budget = (limit - noteReserve -
        markerReserve).coerceAtLeast(100)
    val headChars = budget * 2 / 3
    val tailChars = budget - headChars
    val head = text.take(headChars)
    val tail = text.takeLast(tailChars)
    val omitted = text.length - headChars - tailChars
    val compacted = head +
        "\n…（工具结果太长，中间省略 " + omitted +
        " 字，只给模型看头尾，共 " + text.length + " 字）\n" + tail
    return if (marker.isEmpty() || marker in compacted) compacted
    else compacted + "\n" + marker
}

/** 读屏/截屏类工具：截图排除名单命中时硬拦。 */
private val CAPTURE_TOOLS = setOf(
    "screen", "screenshot_save", "screen_elements")

private fun toolPrecheck(t: Tool, token: Long,
                         ctx: Context? = null,
                         text: String = ""): ToolResult? {
    if (RestoreGate.isRestoring)
        return ToolResult(false, RestoreGate.BLOCKED_TEXT)
    // 演练/指导模式硬闸（Freefall 三档）：只读+模式开关放行。
    // screen_elements 能点编号，不再额外放行（审计清理）。
    // 拒绝理由只算一次落局部变量：以前判空一次、取文案
    // 再算一次硬断言，两次之间模式被改就空指针崩
    val modeRefusal = if (ctx == null) null else
        FreefallLogic.modeRefusal(
            FreefallState.mode(ctx), t.nameEn,
            PLAN_READONLY_TOOLS, text)
    if (modeRefusal != null) return ToolResult(false, modeRefusal)
    // 截图排除：名单里的应用在前台时不读屏不截屏
    if (ctx != null && t.nameEn in CAPTURE_TOOLS &&
        FreefallState.isCaptureExcluded(
            ctx, ApAccessibilityService.lastPackage))
        return ToolResult(false, "当前应用在截图排除名单里，未读屏未截屏。" +
            "要截先说「取消截图排除」或切到别的应用")
    // 计划模式硬闸：只读工具放行，写工具一律拦（AP1 计划模式）
    val planRefusal = if (ctx == null) null else
        planModeRefusal(ctx, t.nameEn, text)
    if (planRefusal != null) return ToolResult(false, planRefusal)
    if (t.risk == Risk.BLOCK)
        return ToolResult(false, "「${t.name}」属于禁止操作，Aperio 不执行")
    if (Stop.isStopped(token))
        return ToolResult(false, "已停止，「${t.name}」没办成")
    if (!t.available())
        return ToolResult(false, "「${t.name}」当前不可用，没办成")
    // 健康探针只拦截确实依赖系统操作通道的工具；纯本地工具
    // 不因 Shizuku/无障碍未启动而被误伤。探针本身不联网、不弹框。
    if (ctx != null && com.xlm.aperiolite.core.HealthProbe.needsChannel(t.nameEn)) {
        val snapshot = com.xlm.aperiolite.core.HealthProbe.probe(ctx)
        val reason = com.xlm.aperiolite.core.HealthProbe
            .unavailableReason(t.nameEn, snapshot)
        if (!reason.isNullOrBlank())
            return ToolResult(false, "「${t.name}」暂不可执行。$reason")
    }
    return null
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
    // 纯只读才拿读锁并发：分级 READ 且不改真数据（双保险，
    // 分级靠名字猜、改数据名单独立维护，任一说写就按写）。
    // 嵌套重入沿用本线程已持的模式，不升不降：持写锁再拿
    // 读锁会被公平队列里排队的写者堵住自锁（队列整段持写
    // 锁跑只读件正是这条路）；持读锁升写锁同样升不上去会
    // 死等（只读外层里嵌套写工具时沿用读锁，外层已决定了
    // 这段的并发面）。finally 解的必须是这里选定的同一把。
    val pureRead = isPureReadTool(t)
    val executionLock: Lock = when {
        toolExecutionRwLock.isWriteLockedByCurrentThread ->
            toolExecutionLock
        toolExecutionRwLock.readHoldCount > 0 ->
            toolExecutionRwLock.readLock()
        pureRead -> toolExecutionRwLock.readLock()
        else -> toolExecutionLock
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
            executionLock.tryLock(100, TimeUnit.MILLISECONDS)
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
        val changesData = com.xlm.aperiolite.core
            .RepeatRunGuard.changesRealData(t.nameEn)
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
        // 外部内容污染标记绑当前任务：本任务读了网页/屏幕/
        // 文件，后续模型发送/删除要先确认，换新任务自动
        // 作废（见 ExternalTaint）。按原始成功打标记：回执
        // 闸把成功翻成失败时外部内容也已读到，不能丢标记
        if (r.ok) ExternalTaint.mark(t.nameEn)
        if (normalized.ok) {
            // 刚办成的工具留进下一轮短名单（JustUsedTools，多轮不断链）
            com.xlm.aperiolite.core.JustUsedTools
                .rememberSuccess(listOf(t.nameEn))
            com.xlm.aperiolite.core.JustUsedTools.persist(ctx)
            // 成功结果登记为下一件的素材（路径/上一轮结果），
            // 缺参时代码补并回显来源，不让模型编路径
            com.xlm.aperiolite.core.TurnMaterialStore
                .recordOutput(normalized.text)
        } else {
            com.xlm.aperiolite.core.JustUsedTools
                .rememberFailure(listOf(t.nameEn))
        }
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
        Stop.restoreBound(previousToken)
        executionLock.unlock()
    }
}

/**
 * 兼容旧调用方：现领令牌只能防「执行前已停止」，防不住排队
 * 期间停了又发新任务的复活。新代码一律用带 token 的版本。
 */
@Deprecated("传任务开始时领的 Stop 令牌，用 runToolSafely(tool, ctx, text, token)")
fun runToolSafely(tool: Tool, ctx: Context, text: String): ToolResult =
    runToolSafely(tool, ctx, text, Stop.token())
