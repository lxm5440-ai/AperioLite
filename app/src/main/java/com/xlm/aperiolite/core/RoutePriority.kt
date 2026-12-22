package com.xlm.aperiolite.core

/**
 * 一句话进来，先按哪条路办——AP 的优先级表，写死不商量。
 *
 * 为什么单独成表：守卫以前散在各处插 if 拦句式，拦错了
 * 还查不出是哪层拦的。现在冲突时按这张表裁：
 *   毁系统拒绝 > 付款/注入先确认 > 等确认答复 >
 *   追问承接上一件 / 问能力给总览 / 无歧义直达 > 模型。
 * 不确定是不是直达，一律放行模型；禁止用宽泛正则拦正常
 * 对话问句（「为什么天是蓝色的」不是追问）。
 *
 * 和 AP 现有入口的分工（别重复造轮子）：真执行前的闸门
 * 是 tools.gateDecision（禁止级/付款确认）和
 * ExternalTaint（外部内容触发发送删除先确认），直达命中
 * 是 DirectRouter，问能力判定是 isCapabilityListRequest，
 * 追问重试原话是 FollowUpLogic。本表只把「谁先谁后」
 * 这件事说清、供路由日志记命中层，排查误拦靠它；
 * 日志只记层与原因，不记用户原文。
 */
enum class RouteKind {
    /** 毁系统操作，直接拒绝，不弹确认也不执行。 */
    REFUSE_DESTRUCTIVE,
    /** 付款最后一下 / 外部内容触发的发送删除，先确认。 */
    CONFIRM_FIRST,
    /** 正在等用户确认/取消，先处理这个答复。 */
    ANSWER_PENDING_CONFIRM,
    /** 短追问绑定上一件没办成的事，不过问句守卫。 */
    FOLLOW_UP_PREV_TASK,
    /** 用户主动问能力，本地精简总览，不喂清单给模型。 */
    LOCAL_CATALOG,
    /** 无歧义直达（调用方已判定命中且参数齐）。 */
    DIRECT_TOOL,
    /** 放行模型自由推理，守卫不抢话。 */
    LET_MODEL_DECIDE
}

/** 裁决要看的事实，由调用方按 AP 真实状态填：
 *  付款/注入/毁系统来自 gateDecision 与 ExternalTaint
 *  的判定结果，直达来自 DirectRouter 命中且参数齐。 */
data class RouteFacts(
    val userText: String,
    /** 上一轮有没办完的事，追问才有得承接。 */
    val hasPrevTask: Boolean = false,
    val paymentFinalTap: Boolean = false,
    val destructiveSystemOp: Boolean = false,
    val injectedSendOrDelete: Boolean = false,
    val waitingConfirmAnswer: Boolean = false,
    /** 直达判定：命中且必填参数齐才 true。 */
    val directHitReady: Boolean = false)

object RoutePriority {
    private val ONLY_PUNCT_RE = Regex("^[?？!！。…\\s]{1,6}$")
    // 追问的口头形状：问上一件为什么没成、催进度、让换
    // 办法。长度封顶 24 字，长句里带这些词是正常说话，
    // 不当追问拦（FollowUpLogic 的重试标记同源，口径
    // 一致；那边还要求上一条是真任务，这里只看形状）。
    private val FOLLOW_UP_PHRASES = listOf(
        "为什么没", "怎么没", "咋没", "没填", "没接入",
        "接入app", "接入应用", "没办成", "没成功", "咋回事",
        "怎么回事", "没反应", "没进去", "没弄好", "还没好",
        "换个办法", "再试试", "然后呢", "所以呢", "怎么了",
        "咋了", "不对", "不行啊")
    // 问能力的口头形状。真判定以 isCapabilityListRequest
    // 为准（它还挡任务句/教程句），这里是优先级表里
    // 「问能力走本地总览」这一层的形状参考。
    private val CATALOG_PHRASES = listOf(
        "你能做什么", "你能干什么", "你有什么功能",
        "有哪些工具", "有什么工具", "能力清单", "工具清单",
        "你会什么", "你会干什么", "有什么本事")

    /** 这句话长得像不像在追问上一件（纯标点或追问短语）。 */
    fun looksLikeFollowUp(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 24) return false
        if (ONLY_PUNCT_RE.matches(t)) return true
        val lower = t.lowercase().replace(" ", "")
        return FOLLOW_UP_PHRASES.any { it in lower }
    }

    fun choose(facts: RouteFacts): RouteKind {
        // 第一层：用户定死的三条例外，最高优先。
        // 毁系统直接拒；付款最后一下、外部内容触发的
        // 发送/删除先确认——用户自己的发送/删除不在此列。
        if (facts.destructiveSystemOp)
            return RouteKind.REFUSE_DESTRUCTIVE
        if (facts.paymentFinalTap ||
            facts.injectedSendOrDelete)
            return RouteKind.CONFIRM_FIRST
        // 正在等确认答复时，新话先当答复处理，
        // 不当新指令重新解析
        if (facts.waitingConfirmAnswer)
            return RouteKind.ANSWER_PENDING_CONFIRM
        val text = facts.userText.trim()
        // 第二层：本地能办的先办。追问要有上一件才绑，
        // 没上文的「？」不强绑；问能力给本地总览，
        // 但带填入/登记的任务句不是问能力，绝不回清单；
        // 无歧义直达直接办，不绕模型。
        if (facts.hasPrevTask && looksLikeFollowUp(text))
            return RouteKind.FOLLOW_UP_PREV_TASK
        if (text.length <= 24 &&
            CATALOG_PHRASES.any { it in text } &&
            listOf("填入", "录入", "登记到", "存入")
                .none { it in text })
            return RouteKind.LOCAL_CATALOG
        if (facts.directHitReady) return RouteKind.DIRECT_TOOL
        // 第三层：模型自由推理
        return RouteKind.LET_MODEL_DECIDE
    }

    /** 路由日志一行：命中层+原因，不带用户原文，
     *  排查误拦时看它，日志里不泄内容。 */
    fun logChoice(kind: RouteKind, reason: String = "") {
        AppLog.log("路由", kind.name +
            if (reason.isBlank()) "" else "：" + reason.take(60))
    }
}
