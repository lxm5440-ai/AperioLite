package com.xlm.aperiolite.core

import android.os.Looper
import android.os.HandlerThread
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch

/**
 * 全应用共享线程池（线程收敛，2026-12-17）。
 *
 * 以前各处裸 `Thread { }.start()`：无上限、无名字（崩溃/卡死时
 * 线程转储看不出是谁）、后台异常走全局未捕获处理直接杀进程。
 * 现在 fire-and-forget 后台活统一走 [launch] / [io]：
 * - 线程数有上限（核心 4、最多 16），队列有界。满了分调用方：
 *   后台线程提交的自己跑（背压，不丢任务）；主线程提交的绝不
 *   自跑（以前 CallerRuns 会把网络/文件活搬上主线程冻界面），
 *   拒绝并回报——[launch] 返回 false 并记日志，直接 execute
 *   的抛 [RejectedExecutionException] 明说未执行，不无声丢；
 * - 线程全是命名守护线程，转储/日志能定位模块；
 * - [launch] 兜住任务异常记 AppLog（脱敏），后台小活出错不再
 *   拖崩整个进程；OutOfMemoryError 不吞，照常往上抛。
 *
 * 不走共享池的（刻意保留专用线程，语义不同，但统一
 * 从 [newDaemonThread] 出，不再裸建）：
 * - 进程输出 reader（Channel/Shizuku/Terminal，要 join 等它读完）；
 * - 长驻循环（NodeServer accept/发现/健康检查、WakeService 待命、
 *   CallBargeIn 监听，要 interrupt/代次控制生命周期）；
 * - 用完要 shutdown 的一次性池（大文件分段、工作流命令、
 *   模型检测）走 [newFixed]/[newSerial] 拿独立池，关池不影响共享池；
 * - 定时任务（节点写看门狗、本地模型空闲释放）走 [newScheduled]
 *   各自一条，互不堵（看门狗被空闲释放堵住等于没看门狗）。
 */
object AppExecutors {

    /** 通用后台池：网络/文件/工具等 fire-and-forget 活。 */
    val io: ExecutorService = boundedPool(
        core = 4, max = 16, queue = 128, name = "ap2-io")

    /** 共享串行道：要求按提交序执行的短活（长活别占，会堵后面）。 */
    val serial: ExecutorService = boundedPool(
        core = 1, max = 1, queue = 256, name = "ap2-serial")

    /** 共享池的协程调度器：协程与旧 launch 共用同一
     *  有界池，不另开线程、不绕过队列上限。 */
    val ioDispatcher: CoroutineDispatcher by lazy {
        io.asCoroutineDispatcher()
    }

    // 进程级协程作用域（技术点 4）：SupervisorJob 让
    // 一件后台活失败不连坐其余；异常口径与 launch
    // 一致（记日志不崩进程，OOM 不吞，取消不算失败）。
    // 作用域本身不取消——每件活的取消走自己的 Job
    // 与 Stop 令牌绑定（launchAsync 的 token 参数）。
    val scope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + ioDispatcher +
            CoroutineExceptionHandler { _, e ->
                if (e is OutOfMemoryError) throw e
                if (e !is CancellationException) {
                    AppLog.log("线程", "协程后台任务失败：" +
                        e.javaClass.simpleName + " " +
                        (e.message ?: "").take(120))
                }
            })
    }

    /**
     * 协程版后台活（替代裸线程/回调链）：返回 Job，
     * 调用方 cancel 它即级联取消子协程。传 [token]
     * （任务开始时领的 Stop 令牌）则用户点停止自动
     * 取消这件活；不传则只靠 Job 本身取消。
     * 异常记日志不崩进程（与 launch 同口径）；
     * CancellationException 原样传播不记失败。
     */
    fun launchAsync(
        tag: String = "bg",
        token: Long? = null,
        block: suspend CoroutineScope.() -> Unit
    ): Job {
        val job = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                throw e
            } catch (e: Throwable) {
                AppLog.log("线程", tag + " 后台任务失败：" +
                    e.javaClass.simpleName + " " +
                    (e.message ?: "").take(120))
            }
        }
        if (token != null) TaskFlow.bindJobToStop(job, token)
        return job
    }

    /**
     * 后台跑一段 fire-and-forget 活，替代裸 `Thread { }.start()`。
     * 异常记日志不崩进程；[tag] 只放模块名，不放用户内容。
     * 排上了返回 true；队列满被拒（主线程不自跑）返回 false
     * 并记日志，调用方要紧的活自己看返回值重试/明说。
     */
    fun launch(tag: String = "bg", block: () -> Unit): Boolean {
        return try {
            io.execute {
                try {
                    block()
                } catch (e: OutOfMemoryError) {
                    throw e
                } catch (e: Throwable) {
                    AppLog.log("线程", tag + " 后台任务失败：" +
                        e.javaClass.simpleName + " " +
                        (e.message ?: "").take(120))
                }
            }
            true
        } catch (e: RejectedExecutionException) {
            AppLog.log("线程", tag + " 后台任务未执行：" +
                (e.message ?: "队列满被拒绝"))
            false
        }
    }

    /** 当前是不是主线程：Looper 判定，单测桩环境退回线程名。 */
    internal fun isMainThread(): Boolean {
        val byLooper = runCatching {
            val mine = Looper.myLooper()
            mine != null && mine === Looper.getMainLooper()
        }.getOrDefault(false)
        return byLooper || Thread.currentThread().name == "main"
    }

    /**
     * 专用 Looper 线程（传感器/相机/无障碍回调）。
     * 这些线程有明确的 Handler/Looper 生命周期，不适合塞进共享池；
     * 统一从这里创建，保留 quitSafely 与回调顺序语义。
     */
    fun newHandlerThread(
        name: String,
        priority: Int = Thread.NORM_PRIORITY
    ): HandlerThread = HandlerThread(name, priority).apply {
        isDaemon = true
        setUncaughtExceptionHandler { thread, error ->
            if (error is OutOfMemoryError) throw error
            AppLog.log("线程", thread.name + " 异常：" +
                error.javaClass.simpleName + " " +
                (error.message ?: "").take(120))
        }
    }

    /** 一次性固定池（用完调用方 shutdown）：线程命名守护、队列有界。 */
    fun newFixed(n: Int, name: String): ThreadPoolExecutor =
        ThreadPoolExecutor(
            n, n, 60, TimeUnit.SECONDS,
            LinkedBlockingQueue(1024), daemonFactory(name),
            rejectionPolicy(name)).apply {
                allowCoreThreadTimeOut(true)
            }

    /** 一次性串行池（用完调用方 shutdown，如工作流逐条命令）。 */
    fun newSerial(name: String): ThreadPoolExecutor =
        ThreadPoolExecutor(
            1, 1, 60, TimeUnit.SECONDS,
            LinkedBlockingQueue(256), daemonFactory(name),
            rejectionPolicy(name)).apply {
                allowCoreThreadTimeOut(true)
            }

    /** 独立定时池（看门狗/空闲释放各自一条，互不堵）。 */
    fun newScheduled(name: String): ScheduledExecutorService =
        ScheduledThreadPoolExecutor(1, daemonFactory(name)).apply {
            removeOnCancelPolicy = true
        }

    /**
     * 专用守护线程（2026-12-23 瘦身收口）：长驻循环
     * （轮询/监听/待命）与进程输出 reader 这类必须拿
     * 线程句柄 interrupt/join 的活，不进共享池（会占
     * 池线程、没法按代次停），但也不再裸 `Thread { }`
     * ——统一从这里出：命名、守护、未捕获异常记日志
     * 不杀进程。返回的线程还没 start，调用方按原节奏
     * start，interrupt/join 语义与裸线程完全一致。
     * 一次性 fire-and-forget 活别用这个，走 [launch]；
     * 「睡一会儿再做」别开线程睡，走 [delay]。
     */
    fun newDaemonThread(name: String, block: () -> Unit): Thread =
        Thread(block, name).apply {
            isDaemon = true
            setUncaughtExceptionHandler { t, e ->
                if (e is OutOfMemoryError) throw e
                AppLog.log("线程", t.name + " 异常：" +
                    e.javaClass.simpleName + " " +
                    (e.message ?: "").take(120))
            }
        }

    /**
     * 延时执行，替代「开裸线程 Thread.sleep 后再做」：
     * 协程 delay 挂起不占线程（技术点 4，以前还养
     * 一条专用调度线程），到点转交 [launch] 跑，
     * 队列满/主线程不自跑的口径不变。返回是否成功
     * 排上。取消句柄不暴露——需要可取消的走
     * [launchAsync] 拿 Job，或看门狗走 [newScheduled]。
     */
    fun delay(tag: String, delayMs: Long,
              block: () -> Unit): Boolean {
        return try {
            launchAsync(tag) {
                kotlinx.coroutines.delay(
                    delayMs.coerceAtLeast(0L))
                launch(tag, block)
            }
            true
        } catch (e: RejectedExecutionException) {
            AppLog.log("线程", tag + " 延时任务未排上：" +
                (e.message ?: "调度池已关闭"))
            false
        }
    }

    /** 命名守护线程工厂：异常记日志，不走全局崩溃处理杀进程。 */
    fun daemonFactory(name: String): ThreadFactory {
        val seq = AtomicInteger(0)
        return ThreadFactory { r ->
            Thread(r, name + "-" + seq.incrementAndGet()).apply {
                isDaemon = true
                setUncaughtExceptionHandler { t, e ->
                    if (e is OutOfMemoryError) throw e
                    AppLog.log("线程", t.name + " 异常：" +
                        e.javaClass.simpleName + " " +
                        (e.message ?: "").take(120))
                }
            }
        }
    }

    private fun boundedPool(
        core: Int, max: Int, queue: Int, name: String
    ): ThreadPoolExecutor = ThreadPoolExecutor(
        core, max, 60, TimeUnit.SECONDS,
        LinkedBlockingQueue(queue), daemonFactory(name),
        rejectionPolicy(name)).apply {
            allowCoreThreadTimeOut(true)
        }

    /**
     * 队列满/池已关的处置：
     * - 池已 shutdown：抛拒绝，任务未执行明说，不假装排上了；
     * - 主线程提交：绝不自跑（网络/文件活上主线程冻界面），
     *   抛 [RejectedExecutionException] 回报，[launch] 接住转
     *   false+日志，直接 execute 的调用方自己处理；
     * - 后台线程提交：调用方自跑背压，不丢任务（串行池满时
     *   这一条会越过排队序，只在队列真满的降级情形发生）。
     */
    internal fun rejectionPolicy(name: String): RejectedExecutionHandler =
        RejectedExecutionHandler { r, pool ->
            when {
                pool.isShutdown -> throw RejectedExecutionException(
                    name + " 线程池已关闭，任务未执行")
                isMainThread() -> {
                    AppLog.log("线程", name +
                        " 队列满，主线程不自跑，任务未执行")
                    throw RejectedExecutionException(
                        name + " 队列满，主线程不自跑，任务未执行")
                }
                else -> {
                    AppLog.log("线程", name + " 队列满，后台调用方自跑")
                    r.run()
                }
            }
        }
}
