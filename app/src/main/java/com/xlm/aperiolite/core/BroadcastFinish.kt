package com.xlm.aperiolite.core

import android.content.BroadcastReceiver
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay

/**
 * goAsync 的 PendingResult 只能 finish 一次，而且必须自己保证。
 *
 * 真机崩溃（2026-12-17，覆盖安装后 MY_PACKAGE_REPLACED）：
 * PermissionBootReceiver 回调里 finish 一次、20 秒兜底又 finish 一次，
 * 进程死在 queued-work-looper 的
 * `IllegalStateException: Broadcast already finished`。
 *
 * 为什么 runCatching { pending.finish() } 兜不住：finish() 本身不抛，
 * 它只是把 finisher 排进系统 QueuedWork 队列，真正 sendFinished 在
 * 另一个线程异步执行，第二次才在那边抛、没人接、直接崩进程。
 * 同理，异步活拖过系统广播超时（约 10 秒）系统已先 finish，
 * 之后再 finish 一样是第二次、一样崩——所以兜底超时必须封在
 * 系统超时之前，活可以继续跑，广播先放行。
 */
class OnceFinisher(private val action: () -> Unit) {
    private val done = AtomicBoolean(false)

    /** 第一次真放行返回 true，之后（回调/兜底/超时谁后到）全是空操作。 */
    fun finish(): Boolean {
        if (!done.compareAndSet(false, true)) return false
        runCatching { action() }.onFailure { AppLog.swallowed("BroadcastFinish", it) }
        return true
    }

    val finished: Boolean get() = done.get()
}

/**
 * 给 goAsync 结果套只放行一次的闸门，并排一个兜底超时：
 * 活先跑完就回调 finish，活拖太久超时先 finish（活在共享池里
 * 继续跑，不被广播超时拖崩），两边谁先到谁算、后到的是空操作。
 * 超时默认 8 秒，封在系统约 10 秒广播超时之前。
 */
fun BroadcastReceiver.PendingResult.onceFinisher(
    timeoutMs: Long = 8_000
): OnceFinisher {
    // 兜底超时走协程 delay（技术点 4）：不再往主线程
    // Handler 排回调；活先跑完 finish 时取消超时协程，
    // 不留一个 8 秒后才空转的回调。谁先到谁算、
    // 后到空操作的口径不变（OnceFinisher 原子闸）。
    val timeoutJob = AtomicReference<Job?>(null)
    val finisher = OnceFinisher {
        timeoutJob.get()?.cancel()
        finish()
    }
    if (timeoutMs > 0) {
        timeoutJob.set(AppExecutors.launchAsync(
            "broadcast-finish") {
            delay(timeoutMs)
            finisher.finish()
        })
    }
    return finisher
}
