package com.xlm.aperiolite.core

/**
 * 统一权限边界（2026-12-23 本地攒批，未构建；借
 * Operit2「权限边界一处裁决」的思路自研，不换栈）。
 *
 * 以前裁决散在各入口：工具闸门（ModelFirstGate 三
 * 例外）、直控远程指令、外部内容污染、工作流无人
 * 值守白名单、插件宿主、局域网签名——每处各写一套
 * if，口径靠注释对齐，改一处漏一处。
 *
 * 本文件只做一件事：把「谁在请求」和「请求事实」
 * 收成一个裁决入口，输出放行/确认/拒绝+原因。
 * 它不新增门槛：用户定死的三例外（毁系统拒绝、
 * 付款最后一下确认、外部内容触发发送/删除确认）
 * 原样由 ModelFirstGate 裁决，这里只按来源组装
 * 事实与解释结果；用户自己的发送/删除/照片/文件
 * 一律放行，不加道德/版权审查。
 *
 * 来源差异只在两处（都是既有行为的收口，不是新规）：
 * - 无人值守（工作流到点自跑）：没人能点确认，
 *   付款/扣费/禁止级操作拒绝跳过并明说；其他动作
 *   是否放行由调用方传入 harmless 事实。当前工作流按既有
 *   产品约定只拦付款与禁止级，不在统一边界里另加白名单。
 * - 远程设备（直控/电脑/节点）：付款确认送回
 *   本机用户点，指令自带「已确认」不算数
 *   （调用方先剥标记，本裁决认 userConfirmed
 *   只来自本机确认回路）。
 *
 * 已接线：ApCommand 直控两处闸门（新指令裁决、
 * 用户确认后复核），主界面/悬浮窗模型工具及插件工具
 * gateDecisionWithReason 均经本裁决；工作流把原有“仅拦付款
 * 与禁止级”的事实传入 UNATTENDED 裁决。调用方继续负责组装
 * 污染、邮件外发、付款和工具风险事实，避免重复判定。
 * 代码插件宿主另保留 @permissions 声明、调用次数上限、
 * 超时/停止冻结；宿主当前仅开放受限读写/提醒/开应用/HTTPS
 * 读取，不提供发送、删除、付款或终端命令。
 * 局域网签名属于身份认证，不属于工具权限裁决，不混入此处。
 */

/** 请求来源：谁在让 AP 办事。 */
enum class RequestSource {
    /** 用户原话/界面直达：本人指令，不设门槛。 */
    USER_DIRECT,
    /** 本机模型选的工具调用。 */
    MODEL,
    /** 外部内容（网页/文件/消息）触发的动作。 */
    EXTERNAL_CONTENT,
    /** 已配对远程设备（直控/电脑/节点）指令。 */
    REMOTE_DEVICE,
    /** 插件代码经宿主调工具。 */
    PLUGIN,
    /** 工作流到点无人值守自跑。 */
    UNATTENDED
}

/**
 * 裁决事实：由调用方按真判定组装（工具风险等级、
 * 付款关键词、污染标记、白名单），裁决只看事实
 * 不猜工具名——工具名分类仍归各判定本体。
 */
data class BoundaryFacts(
    /** 毁系统/禁止级（Risk.BLOCK）。 */
    val destroysSystem: Boolean = false,
    /** 付款/购买最后一下。 */
    val paymentFinalStep: Boolean = false,
    /** 发送/删除类动作。 */
    val sendOrDelete: Boolean = false,
    /** 用户原话里明确要发送/删除。 */
    val userAskedSendOrDelete: Boolean = false,
    /** 本机用户已在确认框点了执行（只认本机回路）。 */
    val userConfirmed: Boolean = false,
    /** 可能扣费（生成图片/视频等）。 */
    val costBearing: Boolean = false,
    /** 只读或无害小动作（无人值守白名单判定）。 */
    val harmless: Boolean = false
)

/** 裁决结果：放行 / 先确认 / 拒绝，带机器可读原因。 */
sealed class BoundaryDecision {
    object Allow : BoundaryDecision()
    data class Confirm(val reason: String) :
        BoundaryDecision()
    data class Refuse(val reason: String) :
        BoundaryDecision()
}

object PermissionBoundary {

    /** 确认原因：付款最后一下（界面文案分开说）。 */
    const val REASON_PAYMENT = "payment"

    /** 确认原因：外部内容触发的发送/删除。 */
    const val REASON_INJECTION = "injection"

    /** 拒绝原因：毁系统/禁止级。 */
    const val REASON_DESTROY = "destroy_system"

    /** 拒绝原因：无人值守不办这类事。 */
    const val REASON_UNATTENDED = "unattended"

    /**
     * 统一裁决。顺序与用户定死口径一致：
     * 毁系统拒绝 > 无人值守硬拦 > 付款确认 >
     * 外部发送/删除确认 > 放行。
     * userConfirmed 只免付款确认（用户已亲手点过），
     * 免不了毁系统拒绝，也免不了无人值守硬拦
     * （到点自跑时没有「刚确认」这回事）。
     */
    fun decide(source: RequestSource,
               facts: BoundaryFacts): BoundaryDecision {
        if (facts.destroysSystem)
            return BoundaryDecision.Refuse(REASON_DESTROY)
        if (source == RequestSource.UNATTENDED) {
            // 没人能点确认：付款/扣费/禁止级由边界拒绝；
            // 其他动作按调用方传入的 harmless 事实沿用既有策略，
            // 不在此处自行扩张为工具白名单。
            return if (facts.harmless &&
                !facts.paymentFinalStep &&
                !facts.costBearing &&
                !facts.sendOrDelete)
                BoundaryDecision.Allow
            else BoundaryDecision.Refuse(REASON_UNATTENDED)
        }
        val gate = ModelFirstGate.gate(
            isPaymentFinalStep = facts.paymentFinalStep &&
                !facts.userConfirmed,
            destroysSystem = false,
            fromExternalContent =
                source == RequestSource.EXTERNAL_CONTENT,
            isSendOrDelete = facts.sendOrDelete &&
                !facts.userAskedSendOrDelete)
        return when (gate) {
            FinalGate.DESTROY_SYSTEM ->
                BoundaryDecision.Refuse(REASON_DESTROY)
            FinalGate.PAYMENT_FINAL_CLICK ->
                BoundaryDecision.Confirm(REASON_PAYMENT)
            FinalGate.EXTERNAL_SEND_OR_DELETE ->
                BoundaryDecision.Confirm(REASON_INJECTION)
            FinalGate.NONE -> BoundaryDecision.Allow
        }
    }
}
