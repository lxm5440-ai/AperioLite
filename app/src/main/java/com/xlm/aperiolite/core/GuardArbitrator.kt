package com.xlm.aperiolite.core

/**
 * Top2 三层守卫仲裁（2026-12-22 Gemini+克劳德评审落地）。
 * 冲突裁决写死：硬边界 > 待确认 > 追问承接/无歧义直达 > 模型。
 * 守卫不再到处插 if 拦句式：不确定是不是直达，一律放行模型；
 * 禁止宽泛正则拦正常对话问句。每轮路由记本地日志命中层
 * （克劳德：排查误拦靠它），日志只记层与原因，不记用户原文。
 */
enum class GuardRoute {
    /** 毁系统操作，直接拒绝。 */
    HARD_REFUSE,
    /** 付款最后一下 / 外部注入触发发送删除，先确认。 */
    HARD_CONFIRM,
    /** 正在等用户确认/取消，先处理确认答复。 */
    PENDING_CONFIRM,
    /** 短追问绑定上一轮上下文，不过问句守卫。 */
    FOLLOW_UP_CONTEXT,
    /** 用户主动问能力，本地精简摘要，不喂清单给模型。 */
    DIRECT_CATALOG,
    /** 无歧义直达（调用方已判定命中且参数齐）。 */
    DIRECT,
    /** 放行模型自由推理，守卫不抢话。 */
    MODEL_FREE
}

data class GuardInput(
    val userText: String,
    val hasRecentContext: Boolean = false,
    val isPaymentFinalStep: Boolean = false,
    val isDestructiveSystemOp: Boolean = false,
    val isInjectedExternalSendOrDelete: Boolean = false,
    val hasPendingConfirm: Boolean = false,
    /** 调用方直达判定：命中且必填参数齐才 true。 */
    val directUnambiguous: Boolean = false)

object GuardArbitrator {
    private val SHORT_FOLLOW_UP_RE = Regex("^[?？!！。…\\s]{1,6}$")
    private val FOLLOW_UP_PHRASES = listOf(
        "为什么没", "怎么没", "咋没", "没填", "没接入",
        "接入app", "接入应用", "没办成", "没成功", "咋回事",
        "怎么回事", "没反应", "没进去", "没弄好", "还没好",
        "换个办法", "再试试", "然后呢", "所以呢", "怎么了",
        "咋了", "不对", "不行啊")
    private val CATALOG_PHRASES = listOf(
        "你能做什么", "你能干什么", "你有什么功能",
        "有哪些工具", "有什么工具", "能力清单", "工具清单",
        "你会什么", "你会干什么", "有什么本事")

    /** 是否短追问形状（纯问号或追问短语，长度封顶防误伤长句）。 */
    fun isFollowUpShape(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 24) return false
        if (SHORT_FOLLOW_UP_RE.matches(t)) return true
        val lower = t.lowercase().replace(" ", "")
        return FOLLOW_UP_PHRASES.any { it in lower }
    }

    fun decide(input: GuardInput): GuardRoute {
        // 第 1 层：硬安全边界（用户定死三条例外，最高优先）
        if (input.isDestructiveSystemOp)
            return GuardRoute.HARD_REFUSE
        if (input.isPaymentFinalStep ||
            input.isInjectedExternalSendOrDelete)
            return GuardRoute.HARD_CONFIRM
        // 待确认状态优先于新指令解析（克劳德分层）
        if (input.hasPendingConfirm)
            return GuardRoute.PENDING_CONFIRM
        val text = input.userText.trim()
        // 第 2 层：追问承接（有上文才绑）/ 能力总览 / 无歧义直达
        if (input.hasRecentContext && isFollowUpShape(text))
            return GuardRoute.FOLLOW_UP_CONTEXT
        if (text.length <= 24 &&
            CATALOG_PHRASES.any { it in text } &&
            listOf("填入", "录入", "登记到", "存入")
                .none { it in text })
            return GuardRoute.DIRECT_CATALOG
        if (input.directUnambiguous) return GuardRoute.DIRECT
        // 第 3 层：模型自由推理
        return GuardRoute.MODEL_FREE
    }

    /** 路由日志一行：命中层+原因，不带用户原文（防日志泄内容）。 */
    fun logRoute(route: GuardRoute, reason: String = "") {
        AppLog.log("路由", route.name +
            if (reason.isBlank()) "" else "：" + reason.take(60))
    }
}
