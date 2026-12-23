package com.xlm.aperiolite.core

/**
 * 后台并发状态快照（2026-12-23 稳定性5步第3步）：
 * 停止代次、会话归属/清场名单、日志条数一次读齐，
 * 供诊断包与排查用。防的是「串」类问题事后无据：
 * 旧任务顶新令牌、切对话素材串话、后台活被停后复活，
 * 以前只能靠猜，现在诊断包里有一份同一时刻的定格。
 *
 * 只读不改任何状态；不含用户内容（会话归属只报哈希，
 * 日志只报条数，全文走 AppLog 自身的脱敏导出）。
 * 各分项各自原子（Stop 状态流、SessionScope 同锁快照、
 * AppLog 同锁快照），拼装顺序固定，读到的代次组合
 * 不会倒退：先读停止再读会话，排查时按代次对齐。
 */
object BackgroundSnapshot {

    data class State(
        val stopGeneration: Long,
        val stopped: Boolean,
        val sessionHasOwner: Boolean,
        val sessionOwnerHash: Int,
        val sessionGeneration: Long,
        val sessionClearers: List<String>,
        val logEntries: Int
    )

    fun capture(): State {
        val stop = Stop.state.value
        val session = SessionScope.snapshot()
        return State(
            stopGeneration = stop.generation,
            stopped = stop.stopped,
            sessionHasOwner = session.hasOwner,
            sessionOwnerHash = session.ownerHash,
            sessionGeneration = session.generation,
            sessionClearers = session.clearers,
            logEntries = AppLog.snapshot().size
        )
    }

    /** 诊断包 state.txt 全文：一行一项，人能直接看。 */
    fun exportText(): String {
        val s = capture()
        return buildString {
            appendLine("停止代次 " + s.stopGeneration +
                "，已停止 " + s.stopped)
            appendLine("会话归属 " +
                if (s.sessionHasOwner)
                    "已绑定(哈希" + s.sessionOwnerHash + ")"
                else "未绑定（清场防串未生效）")
            appendLine("会话代次 " + s.sessionGeneration)
            appendLine("清场注册 " + s.sessionClearers.size +
                " 处：" + s.sessionClearers.joinToString("、"))
            appendLine("运行日志 " + s.logEntries + " 条")
        }
    }
}
