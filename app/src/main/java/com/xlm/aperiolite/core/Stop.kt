package com.xlm.aperiolite.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

// 2026-12-23 重架构第一步：自 Core.kt 机械搬移（同包，行为不变）。

/**
 * 停止开关（最高权限）。
 * 光靠布尔值不够：用户停止后马上发新任务，reset() 会把标记清掉，
 * 旧任务的工具/网络线程再查 stopped 就误以为没停、继续执行。
 * 所以 stop() 推进代次（generation），reset() 只在已停止时推进：
 * 旧任务拿着旧令牌（token）一查就知道自己已被作废。
 * 作用域（2026-12-21 修串扰）：停止是全局最高权限，一停全停；
 * 但没停过时 reset() 不动代次——以前任一界面（聊天/通话/唤醒窗/
 * 工作流/直控）开新任务调 reset() 就作废其它界面正在跑的任务，
 * 现在新任务只领当前代次令牌，不打断别人。
 * 工具线程在 runToolSafely 里 bindCurrent() 绑定令牌，工具内部用
 * shouldAbort() 自查；联网等可取消的活儿用 addListener 注册取消动作，
 * 点停止立刻真取消，不等超时。
 */
object Stop {

    /** 停止状态快照：代次+是否已停止，StateFlow 的值。 */
    data class StopState(val generation: Long, val stopped: Boolean)

    @Volatile var stopped = false
        private set
    private val gen = AtomicLong(0)
    // 状态流（技术点 4）：新代码 collect 它等停止/看代次，
    // 不再挂回调或轮询；旧 addListener 保留给杀进程/断
    // 网络这类必须同步立刻执行的取消动作。
    private val _state = MutableStateFlow(StopState(0L, false))
    val state: StateFlow<StopState> = _state.asStateFlow()
    // stop/reset 的代次推进与状态流发布必须同序：两个
    // 线程同时 stop 时若各推各的，状态流可能先报新代次
    // 再被旧代次盖回，collect 方就等不到自己被作废。
    private val transitionLock = Any()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val bound = object : InheritableThreadLocal<Long?>() {}

    val generation: Long get() = gen.get()

    fun stop() {
        synchronized(transitionLock) {
            stopped = true
            _state.value = StopState(gen.incrementAndGet(), true)
        }
        // 监听在锁外触发：监听里可能再调 stop/reset 或
        // 取消协程，拿着锁调会堵住别的线程的停止
        listeners.forEach { try { it() } catch (e: Exception) { AppLog.swallowed("Stop", e) } }
    }

    fun reset() {
        // 只在真停过时推进代次：被停的旧任务令牌永久作废；
        // 没停过就只是清标记，不作废其它界面在跑的任务。
        synchronized(transitionLock) {
            if (stopped) {
                stopped = false
                _state.value = StopState(gen.incrementAndGet(), false)
            }
        }
    }

    /** 任务开始时领令牌，之后 isStopped(token) 判断自己是否被停/被新任务取代。 */
    fun token(): Long = gen.get()

    fun isStopped(token: Long): Boolean = stopped || token != gen.get()

    /** 把当前代次绑到本线程（子线程继承），工具内部 shouldAbort() 用。 */
    fun bindCurrent(): Long {
        val t = gen.get(); bound.set(t); return t
    }

    /**
     * 把任务开始时领的令牌绑到本线程（子线程继承）。
     * 执行工具必须绑任务自己的令牌，不能绑执行那一刻的当前代次：
     * 旧任务排队/等确认期间用户停了又发新任务（stop/reset-after-stop
     * 推进代次），
     * 绑当前代次会让旧工具顶着新令牌「复活」真执行；
     * 绑旧令牌则 shouldAbort() 一查就知道自己已被作废。
     */
    fun bindToken(token: Long) { bound.set(token) }

    fun unbindCurrent() { bound.remove() }

    /** 当前线程绑定的令牌（嵌套工具执行保存/恢复外层用）。 */
    fun boundToken(): Long? = bound.get()

    /** 嵌套执行结束恢复外层令牌；外层没绑就清掉，不串任务。 */
    fun restoreBound(token: Long?) {
        if (token == null) bound.remove() else bound.set(token)
    }

    /** 本线程的任务是否该停：已点停止，或令牌已被新任务取代。没绑令牌时只看布尔。 */
    fun shouldAbort(): Boolean {
        if (stopped) return true
        val t = bound.get() ?: return false
        return t != gen.get()
    }

    /** 注册停止时立刻执行的取消动作（如取消网络请求）；返回注销函数。 */
    fun addListener(l: () -> Unit): () -> Unit {
        listeners += l
        return { listeners -= l }
    }

    /** 本令牌是否已停止/作废的状态流：collect 它代替
     *  挂回调；值只在真变化时发，不重复刷。 */
    fun stoppedFlow(token: Long): Flow<Boolean> =
        state.map { it.stopped || it.generation != token }
            .distinctUntilChanged()

    /** 挂起等本令牌被停止/作废：不轮询、不占线程；
     *  已经作废的立刻返回。协程被取消时按结构化
     *  并发抛 CancellationException，不吞。 */
    suspend fun awaitStopped(token: Long) {
        state.first { it.stopped || it.generation != token }
    }
}
