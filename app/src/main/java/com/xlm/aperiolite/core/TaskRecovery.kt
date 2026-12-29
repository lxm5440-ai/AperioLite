package com.xlm.aperiolite.core

/**
 * 跨设备任务恢复统一状态机（2026-12-23 本地攒批，
 * 未构建；借 Operit2「任务状态一处定义、断线可
 * 恢复」的思路自研，不换栈、不改协议）。
 *
 * 以前同一套任务状态词散在四处各写一份清单：
 * 直控指令（ApCommand 状态常量）、中转队列合并/
 * 已确认判定/终局判定（MuseRelay 三份字面量清单）、
 * 电脑中转（PcRelay「待电脑处理」）、局域网节点
 * （NodeServer/DeviceLink「待处理」）。清单对不齐
 * 就会出现「这边算终局、那边还当待办重跑」——
 * 跨设备最怕的重复执行正出在这里。
 *
 * 本文件把状态词、终局/已确认口径、合并优先、
 * 恢复裁决收口一处，取值与旧协议逐字相同：
 * - 状态标签是线上协议（中转队列 JSON 里存的
 *   中文词），只收口定义不改取值，旧任务照常认。
 * - 终局 = 不再执行、不再等；已确认（ack）=
 *   终局 + 已收到（对方已落盘接手，裁剪队列时
 *   不能把等回执的任务裁掉——旧口径原样保留：
 *   合并优先清单不含「已收到」，已确认清单含，
 *   两者差一位是有意的，单测锁死）。
 * - 恢复裁决（进程重启/断线重连后看一条任务）：
 *   终局不动；已收到超时判结果未知、永不重跑
 *   （可能已真执行，重复执行比未知更糟）；
 *   待执行未过期才续跑；过期不执行明说。
 *
 * 已接线：ApCommand 状态常量改认本定义、
 * MuseRelay 合并/已确认/终局三处清单改认本定义，
 * 行为逐项等价。未接线（明说）：PcRelay/NodeServer/
 * DeviceLink 的「待电脑处理/待处理」只登记进
 * 待执行别名表供认领，写入处未换（那几处与各自
 * 超时文案绑在一起，换词要连文案一起验，留待
 * 电脑/节点批）；对话同步传输仍未接（ChatSync
 * 只有合并判定，入口未开放，不冒充能同步）。
 */
object TaskRecovery {

    /* ---------- 状态标签（线上协议，取值不变） ---------- */

    const val PENDING_AP = "待 AP 执行"
    const val PENDING_PC = "待电脑处理"
    const val PENDING_NODE = "待处理"
    const val RECEIVED = "已收到"
    const val DONE = "已执行"
    const val FAILED = "执行失败"
    const val STOPPED = "已停止"
    const val NEED_CONFIRM = "需确认"
    const val REFUSED = "已拒绝"
    const val EXPIRED = "已过期"
    const val RETURNED = "已回传"

    /** 待执行别名：三条通道各叫各的，认领时一并认。 */
    val PENDING_LABELS = listOf(
        PENDING_AP, PENDING_PC, PENDING_NODE)

    /**
     * 终局标签：不再执行、不再等回执。
     * 与旧 MuseRelay 合并优先/终局清单逐字一致
     * （不含「已收到」——已收到只是接手不是终局）。
     */
    val TERMINAL_LABELS = listOf(
        RETURNED, DONE, FAILED, STOPPED, NEED_CONFIRM,
        REFUSED, EXPIRED)

    /**
     * 已确认（ack）标签：终局 + 已收到。
     * 队列裁剪只裁已确认的，未确认一条不裁，
     * 防等了很久的任务被悄悄裁掉对不上号。
     */
    val ACKED_LABELS = TERMINAL_LABELS + RECEIVED

    fun isTerminal(status: String): Boolean =
        status in TERMINAL_LABELS

    fun isAcked(status: String): Boolean =
        status in ACKED_LABELS

    fun isPending(status: String): Boolean =
        status in PENDING_LABELS || status.isEmpty()

    /**
     * 中转合并打分（同 id 两版选哪版）：有结果/
     * 回传文件权重最高，终局状态次之。与旧
     * MuseRelay.merge 内联打分逐项等价，只把
     * 状态清单换成本定义。
     */
    fun mergeScore(status: String, hasResult: Boolean,
                   hasResultFile: Boolean): Int =
        (if (hasResult) 2 else 0) +
            (if (hasResultFile) 2 else 0) +
            (if (isTerminal(status)) 1 else 0)

    /* ---------- 恢复裁决 ---------- */

    /** 重启/重连后对一条任务的处置。 */
    enum class Recovery {
        /** 待执行且未过期：续跑。 */
        RESUME,
        /** 终局或刚接手可能在跑：不动。 */
        LEAVE,
        /** 已过期：不执行，明说过期。 */
        EXPIRE,
        /** 已收到却超时无回执：结果未知，永不重跑。 */
        UNKNOWN_NO_RERUN
    }

    /**
     * 恢复裁决纯逻辑（时刻由调用方给，方便单测）。
     * [receivedAt]<=0 表示没记接手时刻，按刚接手
     * 处理不动——宁可等，也不并发重跑。
     */
    fun recoveryOf(status: String, now: Long,
                   expiresAt: Long, receivedAt: Long,
                   staleReceivedMs: Long,
                   terminalLabels: List<String> =
                       TERMINAL_LABELS): Recovery = when {
        status in terminalLabels -> Recovery.LEAVE
        status == RECEIVED ->
            if (receivedAt > 0 &&
                now - receivedAt > staleReceivedMs)
                Recovery.UNKNOWN_NO_RERUN
            else Recovery.LEAVE
        expiresAt > 0 && now > expiresAt ->
            Recovery.EXPIRE
        else -> Recovery.RESUME
    }
}
