package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import android.content.Context
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.RestoreGate
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.Lock

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexToolQueue1 by lazy { Regex("\\s+") }
private val cachedRegexToolQueue2 by lazy { Regex("【失败恢复】[^\n]*(\n(?!\\d+\\. 「)[^\n]*)*") }
private val cachedRegexToolQueue3 by lazy { Regex("\n?（系统计数：[^）]*）") }
private val cachedRegexToolQueue4 by lazy { Regex("\n{3,}") }

/**
 * 多工具顺序执行队列（主聊天/工作/通话/唤醒窗/自动路由共用）。
 *
 * 以前模型一次返回多个 tool_calls 时各路径都只执行第一个，
 * 其余明说未执行或直接丢掉。现在逐个真执行：
 * - 顺序执行，一个失败/不认识/禁止都不吞其余，结果逐条留痕汇总；
 * - 支付类确认闸门不变：碰到要确认的先暂停队列交给界面确认，
 *   确认后从它接着跑，取消只作废它一个、其余照跑；
 * - 停止能中断：每件开跑前查停止，剩余明说未执行；
 * - 防循环/防撑爆：一次最多 [MAX_TOOL_CALLS] 个，超了明说其余
 *   未执行；汇总限长，不把几万字结果塞回界面/模型。
 * 结果回传方式由调用方定：主聊天直接汇总成一条消息，自动路由
 * 把汇总喂回聊天模型说话，通话/唤醒窗念/显示汇总。
 */
const val MAX_TOOL_CALLS = 8

private val TOOL_TARGET_RE = Regex(
    "[^\\s，。；、\"']*(?:/[^\\s，。；、\"']+|\\.[A-Za-z0-9]{2,5})")

// 全局读写锁在 Tools.kt：含写件的队列整段持写锁防多件被
// 别的任务插队并发写同一文件；全只读队列整段持读锁，与
// 外来只读并发，不把只读堵在整批后面。单工具直达/通话/
// 唤醒窗/工作流进同一把锁。支付确认暂停时释放，确认后
// 剩余队列重新排队。

sealed class ToolQueueItem {
    /** [notes] 代码补参/归一回显（素材来源/默认值），
     *  结果里带给用户看用了哪一份。 */
    data class Run(val tool: Tool, val arg: String,
                   val notes: List<String> = emptyList(),
                   /** 强类型参数（技术点 3）：模型调用解析
                    *  时与 arg 文本同源产生；直达/内部构造
                    *  的队列项为空，执行层按旧文本走。 */
                   val typedArgs: ToolArgs = ToolArgs.EMPTY) :
        ToolQueueItem()
    /** 不认识/禁止这类开跑前就定性的失败，占位保顺序，不拖其余。
     *  参数硬问题另带 [argRetryHint]（给模型精准重试一次）
     *  与 [argAskText]（重试后还缺、只问用户一个点），
     *  调用方据此真重问模型一轮，不笼统报参数没给清。
     *  [fallbackToModel]=true 是另一回事（去规则化瘦身）：
     *  模型选错/编造工具名、元工具误调且直达救不回、纯闲聊
     *  硬找工具——这不是失败，不许把「没找到能办它的工具」
     *  当最终回复上屏，退回模型当普通观察自然回答；
     *  [text] 只留内部留痕，[modelObservation] 是喂模型的
     *  观察（不带工具名，免得模型复读）。真执行真失败、
     *  禁止/毁系统、付款、外部注入、已知工具参数问题、
     *  否定/疑问闸门都不走回退，保持硬拦明说。 */
    data class Failed(val name: String, val text: String,
                      val argRetryHint: String = "",
                      val argAskText: String = "",
                      val fallbackToModel: Boolean = false,
                      val modelObservation: String = "") :
        ToolQueueItem()
}

/** 回退给模型时只留这一条原则（用户定）：不报工具名、
 *  不说没有工具、更不许假装已执行。 */
const val TOOL_FALLBACK_PRINCIPLE =
    "没有合适工具就直接自然回答，不要报工具名或说没有工具，" +
        "不要声称已执行任何操作；确实办不了就自然说明这次" +
        "没办成、给出能做的替代或只问一个关键点。"

/**
 * 队列回退计划（纯逻辑，调用方与单测共用一处判定）：
 * [executable] 是要真跑/硬拦明说的件（Run 与非回退 Failed），
 * [fallback] 是退回模型自然答的件，永不进队列、永不上屏。
 * 全部回退（[allFallback]）时调用方回模型自然答且不再带
 * 工具防循环；混合时只跑 [executable]，[observation] 并入
 * 汇总提示让模型顺带自然回应那部分，带不了就日志留痕。
 */
data class ToolQueueFallbackPlan(
    val executable: List<ToolQueueItem>,
    val fallback: List<ToolQueueItem.Failed>
) {
    val allFallback: Boolean
        get() = executable.isEmpty() && fallback.isNotEmpty()

    /** 喂模型的观察：只说原则与定性，不带工具名/内部文案。 */
    val observation: String
        get() = if (fallback.isEmpty()) "" else
            fallback.map { it.modelObservation }
                .filter { it.isNotBlank() }.distinct()
                .joinToString("；")
                .let { obs ->
                    (if (obs.isEmpty()) "" else obs + "。") +
                        TOOL_FALLBACK_PRINCIPLE
                }
}

fun planToolQueueFallback(
    items: List<ToolQueueItem>
): ToolQueueFallbackPlan {
    val fallback = items.filterIsInstance<ToolQueueItem.Failed>()
        .filter { it.fallbackToModel }
    return ToolQueueFallbackPlan(
        executable = items.filterNot {
            it is ToolQueueItem.Failed && it.fallbackToModel },
        fallback = fallback)
}

/** 只留要真跑/硬拦的件：回退件不进队列、不上屏。 */
fun stripToolQueueFallback(
    items: List<ToolQueueItem>
): List<ToolQueueItem> = planToolQueueFallback(items).executable

/** 一条结果：(工具名， 成败， 结果文字)；工具名空 = 队列说明行。 */
typealias ToolQueueResult = Triple<String, Boolean, String>

/**
 * 防绕圈硬停止（套 AP1 anti_loop）：同一工具+同一目标失败 2 次，
 * 90 秒内再来直接明说未执行，不让模型原样重跑同一件办不成的事、
 * 更不许它转头在正文里假报已办成。成功即清零；纯读 SAFE 工具
 * 不计数（查不到再查一次无害）。跨轮保留，进程内有效。
 */
object ToolAntiLoop {
    const val BLOCK_MS = 90_000L
    const val MAX_FAILS = 2
    // 记账算法与熔断共用 FailureLedger（阈值/窗口参数不同）
    private val ledger = FailureLedger(
        MAX_FAILS, BLOCK_MS, staleMs = BLOCK_MS,
        maxEntries = 200, resetAfterBlockExpiry = false)

    fun keyFor(tool: Tool, arg: String): String =
        tool.nameEn + "|" + arg.trim()
            .replace(cachedRegexToolQueue1, " ").take(200)

    /** 还被封多少秒；0 = 没封。 */
    @Synchronized
    fun blockedSecondsLeft(key: String,
                           now: Long = System.currentTimeMillis()): Long =
        ledger.blockedSecondsLeft(key, now)

    @Synchronized
    fun record(key: String, ok: Boolean,
               now: Long = System.currentTimeMillis()) =
        ledger.record(key, ok, now)

    /** 失败恢复提示（错误当数据 ErrorAsData）：按错误
     *  分类告诉模型能不能重试/要不要先核对，核心一条：
     *  不许假报成功。给模型保留、给用户上屏时剥掉
     *  （ResultAudience.forScreen）。 */
    fun failureHint(text: String, toolNameEn: String = "",
                    toolLabel: String = "这件事"): String {
        val err = com.xlm.aperiolite.core.ErrorAsData.from(
            toolLabel, text,
            com.xlm.aperiolite.core.RepeatRunGuard
                .changesRealData(toolNameEn))
        return "\n【失败恢复】这件没办成（" + err.code +
            (if (err.verifyBeforeRetry) "，重试前先核对" else "") +
            "）：" + err.modelHint +
            "；向用户明说没办成和卡在哪，禁止声称已完成。"
    }
}

data class ToolQueueOutcome(
    val results: List<ToolQueueResult>,
    /** 暂停等支付类确认：界面确认/取消后带着剩余队列续跑。 */
    val paused: Boolean = false,
    /** 被停止中断：剩余已在结果里明说未执行。 */
    val aborted: Boolean = false,
    /** 本轮运行编号=Stop 令牌：进度/结果/停止同号对齐，不串轮。 */
    val runId: Long = 0L,
    /** 强类型结果（技术点 3）：与 results 里的真结果
     *  件（工具名非空）逐件同序对应，说明行不在内；
     *  调用方判成败/错误码读它，不再读文案猜。
     *  暂停/中断时只含已定性的件，续跑时经
     *  priorTypedResults 带回保持同序。 */
    val typedResults: List<ToolOutcome> = emptyList()
)

/** 模型 tool_calls → 队列项：禁止/参数问题变失败占位，
 *  不认识/元误调救不回/纯闲聊硬找工具变回退项退回模型，
 *  其余真执行项。 */
fun toolQueueItemsFromCalls(
    tools: List<Tool>, calls: List<Pair<String, String>>, userText: String
): List<ToolQueueItem> {
    // 一批调用共用一个工具索引，不再每条调用全表扫三遍
    val index = ToolIndex(tools)
    // 模型空转多步防线：同工具同参数重复调用只办一次，
    // 不让一批 8/9 步全是内部排查空转（2026-12-22 真机）
    // 可重复动作不去重（下一首两次/上滑两个/音量调大
    // 两次用户真要做两次）；录入/删除/发送等才去重防空转
    val repeatable = setOf("media_control", "app_operate",
        "volume", "screen_brightness", "browser_scroll")
    val userWantsRepeat = listOf("两次", "两遍", "两个",
        "再来", "重复", "刷两个", "滑两次").any { it in userText }
    val seenCalls = mutableSetOf<Pair<String, String>>()
    val distinctCalls = calls.filter { call ->
        val name = index.normalize(call.first)
            .ifEmpty { call.first }
        if (userWantsRepeat || name in repeatable) true
        else seenCalls.add(name to call.second.trim())
    }
    // 元工具误调转回原任务：任务句被模型调成能力清单/
    // 找文件搜原话/查同名应用时，拦截那几件，换成原话
    // 直达命中的真工具办原任务；直达也没有就退回模型
    // 自然答，内部排查细节不上屏
    // 误调判定不要求工具在清单里：模型幻觉出 find_file
    // 这类元工具名、清单里没有时，照样是误调要转回原
    // 任务，不能多出一件上屏的失败占位
    fun misuseName(nameEn: String): String =
        index.normalize(nameEn).ifEmpty {
            nameEn.trim().substringAfterLast('.').lowercase()
        }
    val misuse = distinctCalls.filter { (nameEn, args) ->
        modelMetaMisuse(misuseName(nameEn), args, userText)
    }
    val directBack = if (misuse.isNotEmpty())
        com.xlm.aperiolite.core.DirectRouter.route(userText, tools)
            ?.takeIf { it.nameEn != "capability_list" }
            // 代码预览不走直达抢答（match 恒 false），但模型
            // 已乱调硬伤工具时转回它办原任务，不整屏排查
            ?: if (CodePreviewLogic.isRequest(userText))
                index.tool("code_preview") else null
    else null
    var substituted = false
    return distinctCalls.mapNotNull { (nameEn, args) ->
    val norm = misuseName(nameEn)
    // 禁止级先于一切判定硬拒：以前只在参数解析成功
    // （hit 非空）时才判 BLOCK，原话带「禁止」又会被
    // 否定闸门吞成「好，这件不做了」，空参/坏参还会
    // 落到缺参只问一点/改参重试，等于邀请模型把禁止
    // 的事补齐参数再来；误调回退同理不许盖过禁止。
    // 唯一例外是用户真问能力清单：解析层会改走真清单
    // 救回，不执行模型乱选的禁止工具。
    val capabilityReroute = isCapabilityListRequest(userText) &&
        index.tool("capability_list") != null
    if (!capabilityReroute) {
        index.tool(norm)?.takeIf { it.risk == Risk.BLOCK }
            ?.let { blocked ->
                return@mapNotNull ToolQueueItem.Failed(blocked.name,
                    "「" + blocked.name + "」属于禁止操作，未执行")
            }
    }
    if (modelMetaMisuse(norm, args, userText)) {
        if (directBack != null && !substituted) {
            substituted = true
            return@mapNotNull ToolQueueItem.Run(directBack, userText)
        }
        if (directBack != null) return@mapNotNull null
        // 否定硬闸门不走回退（见 Failed 说明）：用户明说
        // 不要时硬拦明说不做，不退回模型自然答冒充已
        // 承接（已知工具走下面同一判定，元误调/未知
        // 工具以前漏了这一道）。纯疑问不硬拦未知工具：
        // 没真工具可执行，退回模型自然答才是模型为主
        val metaBlock = if (com.xlm.aperiolite.core
                .DirectRouter.isNegated(userText) ||
            com.xlm.aperiolite.core.DirectRouter
                .negatedClauses(userText).isNotEmpty())
            modelCallBlockReason(userText, norm) else ""
        if (metaBlock.isNotEmpty())
            return@mapNotNull ToolQueueItem.Failed(
                index.tool(norm)?.name ?: "这件事", metaBlock)
        // 元工具误调且直达也救不回：不是失败，退回模型
        // 当普通观察自然回答，不上屏「没找到能办它的工具」；
        // 非任务闲聊被硬找工具同理（2026-12-23「搞鸡毛」）
        val pureChat = com.xlm.aperiolite.core.AutoToolRouter
            .pureChatSkipsTools(userText)
        return@mapNotNull ToolQueueItem.Failed(
            index.tool(norm)?.name ?: "这件事",
            "内部留痕：模型误调元工具且直达未救回，退回模型自然答",
            fallbackToModel = true,
            modelObservation = if (pureChat)
                "这句是闲聊，不需要任何工具"
            else "这句没有对应可执行的工具")
    }
    val parsed = parseModelCall(index, nameEn, args, userText)
    val hit = parsed.tool?.takeIf { parsed.text.isNotBlank() }
        ?.let { it to parsed.text }
    // 已有的工具只是参数没给清时不许报「不认识」误导排查；
    // 否定/疑问被硬闸门拦下的要明说原因，不冒充参数问题。
    // 失败文案说人话，不把「模型想调用…」内部过程丢给用户
    val known = if (hit == null)
        index.tool(index.normalize(nameEn)) else null
    val blockReason = if (hit == null && known != null)
        modelCallBlockReason(userText, known.nameEn) else ""
    // 解析层已定性的禁止级再兜一层：不进参数重试/回退
    parsed.blockedTool?.let { blocked ->
        return@mapNotNull ToolQueueItem.Failed(blocked.name,
            "「" + blocked.name + "」属于禁止操作，未执行")
    }
    when {
        // 参数硬问题（枚举圈外/必填错/缺参兜不住）：带
        // RetryOnce 精准纠错，调用方真重问模型一次；
        // 只缺参且原话能直达真工具时下面的 rescue 优先
        parsed.argFailed &&
            parsed.issues.any { it.code != "missing" } ->
            ToolQueueItem.Failed(parsed.tool!!.name,
                parsed.askText,
                argRetryHint = parsed.retryHint,
                argAskText = parsed.askText)
        hit == null && known != null && blockReason.isNotEmpty() ->
            ToolQueueItem.Failed(known.name, blockReason)
        hit == null && known != null -> {
            // 模型空参不报套话：原话能明确对应真工具就直接办
            val rescue = com.xlm.aperiolite.core.DirectRouter
                .route(userText, tools)
                ?.takeIf { it.nameEn != "capability_list" }
            if (rescue != null) ToolQueueItem.Run(rescue, userText)
            else if (parsed.argFailed) ToolQueueItem.Failed(
                known.name, parsed.askText,
                argRetryHint = parsed.retryHint,
                argAskText = parsed.askText)
            else ToolQueueItem.Failed(known.name,
                "「" + known.name + "」没办成：还差具体要办什么，告诉我办什么就行")
        }
        // 未知工具碰否定硬闸门或付款终点同样不回退：
        // 退回模型自然答有假报已办/已付的风险，硬拦明说
        // 未执行（名字用泛称，不把编造的英文名上屏）。
        // 纯疑问+未知工具仍回退自然答（见元误调处说明）
        hit == null && known == null &&
            (com.xlm.aperiolite.core.DirectRouter
                .isNegated(userText) ||
                com.xlm.aperiolite.core.DirectRouter
                    .negatedClauses(userText)
                    .isNotEmpty()) &&
            modelCallBlockReason(userText, norm)
                .isNotEmpty() ->
            ToolQueueItem.Failed("这件事",
                modelCallBlockReason(userText, norm))
        hit == null && known == null &&
            paymentConfirmNeeded(norm, args) ->
            ToolQueueItem.Failed("这件事",
                "付款类操作未执行：没有可确认执行的付款入口")
        // 纯闲聊硬找工具 / 模型编造未知工具名：退回模型
        // 自然回答，不生成上屏文案（text 只内部留痕）
        hit == null &&
            com.xlm.aperiolite.core.AutoToolRouter
                .pureChatSkipsTools(userText) ->
            ToolQueueItem.Failed("",
                "内部留痕：纯闲聊被模型硬找工具，退回模型自然答",
                fallbackToModel = true,
                modelObservation = "这句是闲聊，不需要任何工具")
        hit == null -> ToolQueueItem.Failed(nameEn.ifBlank { "未知工具" },
            "内部留痕：模型调用了不存在的工具，退回模型自然答",
            fallbackToModel = true,
            modelObservation = "这句没有对应可执行的工具")
        hit.first.risk == Risk.BLOCK -> ToolQueueItem.Failed(hit.first.name,
            "「" + hit.first.name + "」属于禁止操作，未执行")
        else -> ToolQueueItem.Run(hit.first, hit.second,
            parsed.notes, parsed.typedArgs)
    }
    }
}

/** 本段队列还能跑几件：确认暂停续跑时已跑的也算进上限，
 *  不因续跑重新计数而一次实际执行超过 [MAX_TOOL_CALLS] 件。 */
internal fun toolQueueAllowed(priorRealCount: Int): Int =
    (MAX_TOOL_CALLS - priorRealCount).coerceAtLeast(0)

/**
 * 同步顺序跑队列（放后台线程）。[onNeedConfirm] 在本线程被调用，
 * 界面层负责切回主线程弹确认，并保存 remaining/results 续跑。
 * [confirmedFirst] = 第一件已确认过（续跑时传），不再重复确认。
 * [onEach] 每件真执行完回调（记日志/学习用），失败占位不回调。
 */
fun runToolQueueSequential(
    ctx: Context,
    items: List<ToolQueueItem>,
    // 任务开始时领的停止令牌，逐件传给 runToolSafely 必传版；
    // 默认现领只为兼容还没传的主界面调用（防不住排队复活，主界面待改传）
    token: Long = Stop.token(),
    confirmedFirst: Boolean = false,
    // 用户本轮原话：注入确认判定用（本人明确删/发指令豁免）
    userText: String = "",
    priorResults: List<ToolQueueResult> = emptyList(),
    isAborted: () -> Boolean = { Stop.stopped },
    onProgress: (tool: Tool, arg: String, index: Int, total: Int) -> Unit =
        { _, _, _, _ -> },
    onEach: (tool: Tool, arg: String, result: ToolResult) -> Unit =
        { _, _, _ -> },
    // 确认暂停续跑时带回已定性的强类型结果，保持同序；
    // 放 onEach 后不打乱存量位置参数调用
    priorTypedResults: List<ToolOutcome> = emptyList(),
    // reason: "payment"=支付/扣费确认；"injection"=外部内容
    // 触发的发送/删除确认（界面文案分开说，不混成扣费）
    onNeedConfirm: (item: ToolQueueItem.Run,
                    remaining: List<ToolQueueItem>,
                    resultsSoFar: List<ToolQueueResult>,
                    reason: String) -> Unit
): ToolQueueOutcome {
    // 令牌作废同样算中断：排队/等确认期间停了又发新任务，剩余不许复活
    val abortedNow = { isAborted() || Stop.isStopped(token) }
    // 恢复门闩代次：队列开跑时捕获，期间恢复过（epoch 变）
    // 剩余工具全部作废明说，不拿旧上下文继续执行
    val epoch = RestoreGate.capture()
    // 注入污染：本批之前读过外部内容（标记期内）或本批里
    // 先读后删/发，后面的发送/删除要先确认（见 ExternalTaint）
    var tainted = ExternalTaint.active()
    val results = priorResults.toMutableList()
    // 续跑调用方没带回强类型结果时，按 priorResults
    // 真结果件逐件升四态补齐，同序不变量不靠调用方
    // 自觉；带回了就原样用（错误码更准）
    val typedResults = if (priorTypedResults.size >=
        ToolPipeline.realCount(priorResults))
        priorTypedResults.toMutableList()
    else priorResults.filter { it.first.isNotEmpty() }
        .map { ToolOutcome.fromLegacy(
            ToolResult(it.second, it.third), it.first) }
        .toMutableList()
    // 真结果件与强类型结果同序登记：一处登记两边，
    // 防以后加分支只记一边导致错位
    fun record(name: String, outcome: ToolOutcome,
               body: String = outcome.text) {
        results += ToolQueueResult(name, outcome.ok, body)
        typedResults += outcome
    }
    // 队列层兜底：回退项即使被调用方直接传进来（重新生成/
    // 通话等没接回模型自然答的路），也不记录成失败上屏，
    // 只日志留痕；全部回退时结果为空，调用方据此回模型或
    // 保持原回复，不许再拼「没有工具结果」类套话
    val fallbackPlan = planToolQueueFallback(items)
    if (fallbackPlan.fallback.isNotEmpty())
        AppLog.log("ToolQueue", "回退模型自然答 " +
            fallbackPlan.fallback.size + " 件，不进队列不上屏：" +
            fallbackPlan.fallback.joinToString("、") {
                it.name.ifBlank { "闲聊" } })
    val effectiveItems = fallbackPlan.executable
    val priorReal = ToolPipeline.realCount(priorResults)
    // 队列计划统一走 ToolPipeline.planQueue（上限/超额/总数一处算）
    val plan = ToolPipeline.planQueue(effectiveItems, priorReal)
    val total = plan.total
    val capped = plan.capped
    val overCap = plan.overCap
    if (effectiveItems.isEmpty()) return ToolQueueOutcome(results,
        runId = token, typedResults = typedResults)
    // 选锁：本批真执行件全是纯只读（失败占位不执行不算）
    // 就持读锁，与外来只读并发；混一件写/导航就整段写锁
    // 独占防插队。嵌套在本线程已持写锁里沿用写锁重入；
    // 已持读锁又要写锁升不上去，与旧行为一致排队等停止
    // （只读外层里嵌套写队列本就不该发生）。
    val queueLock: Lock = when {
        toolExecutionRwLock.isWriteLockedByCurrentThread ->
            toolExecutionLock
        // 付款确认件哪怕名字像只读（如 mcp_ 查询名带付款
        // 词）也走写锁：确认暂停要释放锁等用户，读锁队列
        // 不释放会把写工具堵在确认等待后面
        capped.all { it !is ToolQueueItem.Run ||
            (isPureReadTool(it.tool) &&
                !paymentConfirmNeeded(it.tool, it.arg)) } ->
            toolExecutionReadLock
        else -> toolExecutionLock
    }
    // 排队等全局锁；等待期间被停止就直接明说未执行，
    // 不傻等别的队列跑完才发现自己已被取消
    var locked = false
    var waitedMs = 0L
    var waitingNotified = false
    while (!locked) {
        if (abortedNow()) {
            results += ToolQueueResult("", false,
                "已停止，剩余 " + effectiveItems.size + " 个工具未执行")
            return ToolQueueOutcome(results, aborted = true,
                runId = token, typedResults = typedResults)
        }
        locked = try {
            queueLock.tryLock(200, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            results += ToolQueueResult("", false,
                "已停止，剩余 " + effectiveItems.size + " 个工具未执行")
            return ToolQueueOutcome(results, aborted = true,
                runId = token, typedResults = typedResults)
        }
        if (!locked) {
            waitedMs += 200
            if (!waitingNotified && waitedMs >= 1000) {
                waitingNotified = true
                com.xlm.aperiolite.core.ToolProgress.report(
                    "前面还有工具在执行，本批工具排队中…")
            }
        }
    }
    try {
    var firstConfirmed = confirmedFirst
    var doneCount = priorReal
    for ((i, item) in capped.withIndex()) {
        if (!RestoreGate.check(epoch)) {
            val left = capped.size - i + overCap
            results += ToolQueueResult("", false,
                RestoreGate.BLOCKED_TEXT + "，剩余 " + left +
                    " 个工具未执行")
            return ToolQueueOutcome(results, aborted = true,
                runId = token, typedResults = typedResults)
        }
        if (abortedNow()) {
            val left = capped.size - i + overCap
            results += ToolQueueResult("", false,
                "已停止，剩余 " + left + " 个工具未执行")
            return ToolQueueOutcome(results, aborted = true,
                runId = token, typedResults = typedResults)
        }
        when (item) {
            is ToolQueueItem.Failed -> {
                record(item.name,
                    ToolOutcome.Failure(item.text,
                        if (item.argRetryHint.isNotBlank())
                            ToolErrorCode.INVALID_PARAM
                        else ToolErrorCode.UNKNOWN),
                    item.text + if (item.argRetryHint
                            .isNotBlank())
                        "\n【失败恢复】" + item.argRetryHint
                    else ToolAntiLoop.failureHint(item.text))
                doneCount++
            }
            is ToolQueueItem.Run -> {
                // 调用方可能传未包装的坏插件：统一安全包装，
                // 名字/风险/说明抛异常只影响它自己
                val safeItem = try {
                    item.copy(tool = item.tool.safe())
                } catch (e: OutOfMemoryError) {
                    throw e
                } catch (_: Throwable) {
                    record(item.tool.name,
                        ToolOutcome.Refused("工具插件异常，未执行"),
                        "工具插件异常，未执行" +
                            ToolAntiLoop.failureHint("插件异常"))
                    doneCount++
                    firstConfirmed = false
                    continue
                }
                val tool = safeItem.tool
                // 闸门判定抛异常 fail-closed（审计：原来 catch
                // 成 RUN_DIRECT，付款确认能被异常绕过）。判不
                // 出来就不执行这一件，明说，其余照跑。
                // 闸门统一走 ModelFirstGate 三例外
                // （gateDecisionWithReason 组装真事实：
                // 毁系统/付款/注入发送删除），队列不再
                // 自己拼 injectionConfirm 第二套判定
                val gatePair = try {
                    gateDecisionWithReason(tool, safeItem.arg,
                        userText, tainted)
                } catch (e: OutOfMemoryError) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                val gate = gatePair?.first
                val injectionConfirm =
                    gatePair?.second == "injection"
                when {
                    tool.risk == Risk.BLOCK ||
                        gate == GateDecision.REFUSED -> {
                        record(tool.name, ToolOutcome.Refused(
                            "「" + tool.name + "」属于禁止操作，未执行"))
                        doneCount++
                    }
                    gate == null -> {
                        record(tool.name, ToolOutcome.Refused(
                            "「" + tool.name +
                                "」执行闸门判定异常，未执行"),
                            "「" + tool.name +
                                "」执行闸门判定异常，未执行" +
                                ToolAntiLoop.failureHint("闸门异常"))
                        doneCount++
                    }
                    (gate == GateDecision.NEED_CONFIRM ||
                        injectionConfirm) &&
                        !firstConfirmed -> {
                        // 没配好/没说清的生成确认了也办不了：
                        // 直接记失败接着跑其余，不弹确认卡；
                        // describe 抛异常只记这一件失败，不杀队列
                        val desc = try {
                            tool.describe(safeItem.arg)
                        } catch (e: OutOfMemoryError) {
                            throw e
                        } catch (apErr: Throwable) { AppLog.swallowed("ToolQueue", apErr);
                            "工具插件异常，未执行"
                        }
                        if (desc.startsWith("现在没有能") ||
                            (desc.startsWith("还差要") ||
                            desc.startsWith("还没说清"))) {
                            record(tool.name,
                                ToolOutcome.Failure(desc))
                            doneCount++
                        } else {
                            // 暂停等确认：先释放串行锁再回调，
                            // 确认期间别的工具能跑，确认后剩余
                            // 队列重新进本函数重新排队续跑。
                            // 嵌套队列（持锁层数>1）只退本层，
                            // 不把外层工具的锁也放掉。
                            val remaining = capped.drop(i + 1) +
                                effectiveItems.drop(capped.size)
                            if (queueLock === toolExecutionLock &&
                                toolExecutionLock.holdCount == 1) {
                                queueLock.unlock()
                                locked = false
                            }
                            val callbackOk = try {
                                onNeedConfirm(safeItem, remaining,
                                    results.toList(),
                                    // gateDecisionWithReason 对
                                    // 注入与付款都返回
                                    // NEED_CONFIRM，只靠 reason
                                    // 区分：注入确认不许误报成
                                    // 付款确认（界面文案分开说）
                                    if (injectionConfirm)
                                        "injection" else "payment")
                                true
                            } catch (e: OutOfMemoryError) {
                                throw e
                            } catch (_: Throwable) {
                                false
                            }
                            if (!callbackOk) {
                                // 确认界面没打开：明说未执行，
                                // 不让队列线程死掉界面一直忙
                                record(tool.name,
                                    ToolOutcome.Refused(
                                        "确认界面打开失败，「" +
                                            tool.name +
                                            "」未执行"))
                                if (remaining.isNotEmpty()) {
                                    results += ToolQueueResult(
                                        "", false,
                                        "剩余 " + remaining.size +
                                            " 个工具未执行")
                                }
                                return ToolQueueOutcome(results,
                                runId = token,
                                typedResults = typedResults)
                            }
                            return ToolQueueOutcome(results,
                                paused = true, runId = token,
                                typedResults = typedResults)
                        }
                    }
                    else -> {
                      // 防绕圈：同一件非纯读事失败 2 次封 90 秒，
                      // 封锁期内明说未执行，不真跑、不假报
                      val loopKey = if (tool.risk == Risk.SAFE) null
                          else ToolAntiLoop.keyFor(tool, safeItem.arg)
                      val blockedLeft = loopKey?.let {
                          ToolAntiLoop.blockedSecondsLeft(it) } ?: 0
                      if (blockedLeft > 0) {
                        record(tool.name, ToolOutcome.Refused(
                            "「" + tool.name + "」同一件事刚失败过 " +
                                ToolAntiLoop.MAX_FAILS +
                                " 次，先停 " + blockedLeft +
                                " 秒防绕圈，未执行"),
                            "「" + tool.name + "」同一件事刚失败过 " +
                                ToolAntiLoop.MAX_FAILS + " 次，先停 " +
                                blockedLeft + " 秒防绕圈，未执行；" +
                                "换个办法或等会儿再说" +
                                ToolAntiLoop.failureHint(
                                    "防绕圈", tool.nameEn,
                                    tool.name))
                        doneCount++
                      } else {
                        // 界面进度/日志回调坏了只丢回调，不拖死
                        // 队列线程让界面一直忙、剩余工具不跑
                        try {
                            onProgress(tool, safeItem.arg,
                                doneCount + 1, total)
                        } catch (e: OutOfMemoryError) {
                            throw e
                        } catch (e: Throwable) { AppLog.swallowed("ToolQueue", e) }
                        // runToolSafely 之外再兜一层：插件异常只
                        // 记这一件失败，队列线程不死、其余照跑。
                        // 同步执行没法安全硬超时（强杀线程会留
                        // 半截写入），超时靠工具自身/停止令牌。
                        // 已确认的付款类带标记进工具，工具内复查
                        // 时认标记不重复拦（直达未确认的会被工具拦下）
                        // 标记统一：凡付款闸门工具（browser_/
                        // pc_/mcp_）确认后都带同一标记，工具内
                        // 复查认标记不重复拦、解析前剥掉。生成
                        // 类不带标记——它的确认只认队列的
                        // firstConfirmed，标记写进参数会被模型
                        // 伪造绕过扣费确认。
                        // 标记只给工具内会复查并剥标记的
                        // browser_/pc_/mcp_；屏幕点击/终端命令
                        // 带标记会解析错位（点击目标/命令多一行），
                        // 它们确认靠 firstConfirmed 本身
                        val runArg = if (firstConfirmed &&
                            listOf("browser_", "pc_", "mcp_").any {
                                tool.nameEn.startsWith(it) } &&
                            paymentConfirmNeeded(tool, safeItem.arg))
                            safeItem.arg + "\n" + PAYMENT_CONFIRMED_MARKER
                        else safeItem.arg
                        val outcome = try {
                            runToolSafelyTyped(tool, ctx,
                                ToolCallRequest(tool.nameEn,
                                    safeItem.typedArgs,
                                    runArg, token), token)
                        } catch (e: OutOfMemoryError) {
                            throw e
                        } catch (_: Throwable) {
                            ToolOutcome.Failure(
                                "工具插件异常，没确认办成")
                        }
                        val r = outcome.toLegacy()
                        try {
                            onEach(tool, safeItem.arg, r)
                        } catch (e: OutOfMemoryError) {
                            throw e
                        } catch (e: Throwable) { AppLog.swallowed("ToolQueue", e) }
                        // 缺权限/缺参/取消不喂防绕圈：用户修好
                        // 权限立刻重试不该被封90秒
                        if (loopKey != null && (r.ok ||
                                listOf("权限", "没开", "未授权",
                                    "无障碍", "还差", "缺",
                                    "取消", "未接入", "没接入")
                                    .none { it in r.text }))
                            ToolAntiLoop.record(loopKey, r.ok)
                        // 本批读了外部内容，后面的发送/删除进注入确认
                        if (r.ok && ExternalTaint.isExternalRead(
                                tool.nameEn)) tainted = true
                        val body0 = r.text.ifBlank {
                            "「" + tool.name +
                                "」没有返回结果，没确认办成" }
                        // 代码补参/归一回显：用了哪份素材、
                        // 哪个默认值，用户看得见不猜
                        val body = if (safeItem.notes.isEmpty())
                            body0 else body0 + "\n（" +
                            safeItem.notes.joinToString("；") +
                            "）"
                        record(tool.name,
                            // 强类型结果文本与汇总 body 对齐
                            // （补参回显/失败恢复提示只进
                            // body，outcome.text 保持工具
                            // 原结果，不把内部提示当结果）
                            outcome,
                            if (r.ok) body
                            else body + ToolAntiLoop.failureHint(
                                body, tool.nameEn, tool.name))
                        doneCount++
                      }
                    }
                }
            }
        }
        firstConfirmed = false
    }
    if (overCap > 0) results += ToolQueueResult("", false,
        "一次最多执行 " + MAX_TOOL_CALLS + " 个工具，其余 " +
            overCap + " 个未执行；需要的话再说一次")
    return ToolQueueOutcome(results, runId = token,
        typedResults = typedResults)
    } finally {
        if (locked) queueLock.unlock()
    }
}

/**
 * 剥内部提示：【失败恢复】是给模型看的下一步指导，
 * 不是给用户看的话（2026-12-21 真机漏到界面）。
 * 给用户/朗读/落盘的汇总一律剥掉，喂模型时才保留。
 */
fun stripInternalHints(text: String): String {
    // 逐段剥：多件汇总里每件的内部提示只删该段，
    // 不截掉后面几件结果；系统计数同样不给用户看
    var t = text.replace(
        cachedRegexToolQueue2, "")
    t = t.replace(cachedRegexToolQueue3, "")
    return t.replace(cachedRegexToolQueue4, "\n\n").trim()
}

/**
 * 结果汇总限长：单件保持原文（和以前单工具一致），多件编号逐条，
 * 每件按总预算截断并明说截断，不让长结果把汇总/模型上下文撑爆。
 * [forModel]=true 才保留【失败恢复】内部提示，默认给用户看剥掉。
 */
fun formatToolQueueResults(results: List<ToolQueueResult>,
                           forModel: Boolean = false): String {
    // 空汇总=全部回退模型自然答：返回空不上屏套话，
    // 调用方据此回模型/保持原回复（见队列层兜底）
    if (results.isEmpty()) return ""
    val real = results.filter { it.first.isNotEmpty() }
    if (real.size == 1 && results.size == 1) {
        val raw = if (forModel)
            com.xlm.aperiolite.core.ResultAudience
                .keepForModel(results[0].third)
            else com.xlm.aperiolite.core.ResultAudience
                .forScreen(results[0].third)
        // 单件失败也要带失败前缀：原文可能是「已删除…」式
        // 文案，不带前缀会被当成办成了
        val text = if (!results[0].second &&
            !raw.startsWith("失败") && !raw.startsWith("未执行") &&
            "未执行" !in raw.take(30) && "失败" !in raw.take(30))
            "失败：" + raw else raw
        // 喂模型走头+尾截断（6000，保文末媒体标记）；
        // 给用户看保留 8000 只截头
        return if (forModel) compactResultForModel(text)
        else if (text.length <= 8000) text
        else text.take(8000) + "\n…（结果太长，只显示前 8000 字）"
    }
    val perItem = (6000 / maxOf(real.size, 1)).coerceIn(500, 2000)
    var n = 0
    return results.joinToString("\n") { (name, ok, rawText) ->
        val text = if (forModel)
            com.xlm.aperiolite.core.ResultAudience
                .keepForModel(rawText)
            else com.xlm.aperiolite.core.ResultAudience
                .forScreen(rawText)
        if (name.isEmpty()) text
        else {
            n++
            val body = if (forModel)
                compactResultForModel(text, perItem)
            else if (text.length <= perItem) text
            else text.take(perItem) + "…（结果太长，已截断）"
            n.toString() + ". 「" + name + "」" +
                (if (ok) "" else "失败：") + body
        }
    }
}

/**
 * 过程状态文案：执行时活动条/通话胶囊/唤醒窗实时显示在干什么，
 * 不只笼统「思考中」。文件类说清打开/删除/移动/修改等动作并带
 * 目标文件名（认得出时），其余说「正在调用工具「名」」。
 */
fun toolActionLabel(tool: Tool, arg: String = ""): String {
    val t = tool.safe()
    val action = when (t.nameEn) {
        "find_file" -> "正在查找文件"
        "list_files" -> "正在打开目录"
        "read_file" -> "正在打开文件"
        "write_file" -> "正在修改文件"
        "delete_files" -> "正在删除文件"
        "move_file" -> "正在移动文件"
        "copy_file" -> "正在复制文件"
        "make_directory" -> "正在新建文件夹"
        "file_info" -> "正在查看文件信息"
        "file_unzip" -> "正在解压文件"
        "file_zip" -> "正在压缩文件"
        "make_doc" -> "正在生成文档"
        "web_search" -> "正在联网搜索"
        "read_url" -> "正在打开链接读取"
        "github_query" -> "正在查询 GitHub"
        "open_app" -> "正在打开应用"
        "generate_image" -> "正在生成图片"
        "generate_video", "resume_video" -> "正在生成视频"
        "terminal", "root_cmd" -> "正在执行命令"
        "screenshot_save" -> "正在截屏保存"
        "navigate" -> "正在打开导航"
        "dial" -> "正在拨号"
        "sms_compose" -> "正在准备短信"
        else -> when {
            "删除" in t.name -> "正在删除"
            "移动" in t.name -> "正在移动"
            "复制" in t.name -> "正在复制"
            "修改" in t.name || "写入" in t.name || "编辑" in t.name ->
                "正在修改"
            "打开" in t.name -> "正在打开"
            "下载" in t.name -> "正在下载"
            "上传" in t.name -> "正在上传"
            "搜索" in t.name || "查找" in t.name -> "正在搜索"
            "生成" in t.name -> "正在生成"
            "发送" in t.name -> "正在发送"
            "读取" in t.name || "读" in t.name -> "正在读取"
            else -> "正在调用工具「" + t.name + "」"
        }
    }
    // 文件类带上目标名，过程看得见在动哪个文件
    val fileTool = t.nameEn in listOf("find_file", "list_files",
        "read_file", "write_file", "delete_files", "move_file",
        "copy_file", "make_directory", "file_info", "file_unzip",
        "file_zip") || "文件" in t.name
    val target = if (!fileTool) "" else TOOL_TARGET_RE
        .find(arg)?.value?.substringAfterLast('/')
        ?.take(40).orEmpty()
    return action + (if (target.isEmpty()) "" else "「" + target + "」") + "…"
}

/** 单件完成/失败状态（多工具时带第几个/共几个，失败也接着下一个）。 */
fun toolDoneLabel(tool: Tool, ok: Boolean,
                  index: Int = 0, total: Int = 0): String {
    val t = tool.safe()
    val pos = if (total > 1) "（" + index + "/" + total + "）" else ""
    return if (ok) "✓「" + t.name + "」完成" + pos
    else "✗「" + t.name + "」失败" + pos +
        if (total > 1 && index < total) "，接着下一个" else ""
}
