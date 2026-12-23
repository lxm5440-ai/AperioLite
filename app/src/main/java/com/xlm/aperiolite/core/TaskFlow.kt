package com.xlm.aperiolite.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow

/**
 * 协程流 + 取消级联（2026-12-23 技术点 4，本地攒批
 * 未构建）。
 *
 * 以前取消靠两套回调：Stop.addListener 注册取消动作、
 * ToolProgress.listen 注册进度回调。回调的问题是
 * 生命周期全靠调用方记得注销，漏注销就串任务；
 * 而且「等停止」只能轮询 shouldAbort 或挂回调，
 * 协程里没法自然地挂起等待、更没法让取消顺着
 * 父子 Job 自动传下去。
 *
 * 本文件把两件事收口（旧回调 API 全部保留，存量
 * 调用方一字不改）：
 * - 状态流：Stop.state（StateFlow）与
 *   ToolProgress.state（StateFlow）是状态的唯一
 *   读口，新代码 collect 它，不再挂回调；
 * - 取消级联：[bindJobToStop] 把一个 Job 绑到任务
 *   令牌上，用户点停止（或令牌被新任务取代）立刻
 *   cancel 这个 Job，取消顺父子关系传给所有子
 *   协程；Job 结束自动注销监听，不漏不串。
 *
 * 诚实边界：正在跑的阻塞式工具（Tool.run 同步执行）
 * 没法被协程取消硬打断——强杀线程会留半截写入，
 * 与 ToolQueue 现有口径一致。取消级联保证的是：
 * 挂起等待（delay/网络挂起/等停止）立刻醒、子协程
 * 全停、队列剩余件不再开跑、已跑完的结果按停止
 * 作废不采用。阻塞段靠工具内部 Stop.shouldAbort
 * 自查与 Stop 监听杀进程/断网络（存量机制不变）。
 */

/** 一件工具的运行状态（ToolProgress.state 的值）。 */
sealed interface ToolRunState {
    val token: Long
    val toolName: String

    data class Running(
        override val token: Long,
        override val toolName: String,
        val progress: String = "",
        val startedAt: Long = System.currentTimeMillis()
    ) : ToolRunState

    data class Finished(
        override val token: Long,
        override val toolName: String,
        val ok: Boolean,
        val text: String,
        val finishedAt: Long = System.currentTimeMillis()
    ) : ToolRunState

    data class Cancelled(
        override val token: Long,
        override val toolName: String,
        val text: String,
        val finishedAt: Long = System.currentTimeMillis()
    ) : ToolRunState
}

object TaskFlow {

    /**
     * 把 [job] 绑到停止令牌：停止/令牌作废立刻取消
     * 它（子协程随之级联取消）。绑定时令牌已作废
     * 的立刻取消，不让旧任务顶着新代次跑。
     * 返回注销函数；job 自然结束时也自动注销，
     * 调用方忘了注销不漏监听。
     */
    fun bindJobToStop(job: Job, token: Long): () -> Unit {
        if (Stop.isStopped(token)) {
            job.cancel(CancellationException("已停止，未执行"))
            return {}
        }
        val unregister = Stop.addListener {
            // 监听在每次 stop() 时触发；只取消自己
            // 令牌已作废的 job，别误伤新任务
            if (Stop.isStopped(token)) {
                job.cancel(CancellationException("已停止"))
            }
        }
        job.invokeOnCompletion { unregister() }
        // 注册与复查之间可能刚停：再查一次堵竞态，
        // 否则这次停止的监听已经发完、job 永远等不到
        if (Stop.isStopped(token)) {
            job.cancel(CancellationException("已停止"))
        }
        return unregister
    }

    /**
     * 在当前协程里跑 [block]，并把停止取消级联进来：
     * 用户停止 -> 当前 Job 被取消 -> block 里所有
     * 挂起等待立刻抛 CancellationException、子协程
     * 全停。CancellationException 原样往上抛不吞
     * （吞了取消就等于没停，结构化并发的铁律）。
     */
    suspend fun <T> withStopCancellation(
        token: Long,
        block: suspend () -> T
    ): T {
        val job = currentCoroutineContext()[Job]
            ?: return block()
        val unregister = bindJobToStop(job, token)
        try {
            return block()
        } finally {
            unregister()
        }
    }

    /** 挂起等本任务被停止/作废（不轮询、不占线程）。 */
    suspend fun awaitStopped(token: Long) =
        Stop.awaitStopped(token)

    /** 本任务是否已停止的状态流（collect 它代替回调）。 */
    fun stoppedFlow(token: Long): Flow<Boolean> =
        Stop.stoppedFlow(token)
}
