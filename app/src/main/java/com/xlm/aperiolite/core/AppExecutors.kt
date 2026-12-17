package com.xlm.aperiolite.core

import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 全应用共享线程池（线程收敛，2026-12-17）。
 *
 * 以前各处裸 `Thread { }.start()`：无上限、无名字（崩溃/卡死时
 * 线程转储看不出是谁）、后台异常走全局未捕获处理直接杀进程。
 * 现在 fire-and-forget 后台活统一走 [launch] / [io]：
 * - 线程数有上限（核心 4、最多 16），队列有界，满了调用方自己跑
 *   （背压，不丢任务、不无声拒绝；队列 128 正常到不了）；
 * - 线程全是命名守护线程，转储/日志能定位模块；
 * - [launch] 兜住任务异常记 AppLog（脱敏），后台小活出错不再
 *   拖崩整个进程；OutOfMemoryError 不吞，照常往上抛。
 *
 * 不走这里的（刻意保留专用线程，语义不同）：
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

    /**
     * 后台跑一段 fire-and-forget 活，替代裸 `Thread { }.start()`。
     * 异常记日志不崩进程；[tag] 只放模块名，不放用户内容。
     */
    fun launch(tag: String = "bg", block: () -> Unit) {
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
    }

    /** 一次性固定池（用完调用方 shutdown）：线程命名守护、队列有界。 */
    fun newFixed(n: Int, name: String): ThreadPoolExecutor =
        ThreadPoolExecutor(
            n, n, 60, TimeUnit.SECONDS,
            LinkedBlockingQueue(1024), daemonFactory(name),
            callerRuns(name)).apply {
                allowCoreThreadTimeOut(true)
            }

    /** 一次性串行池（用完调用方 shutdown，如工作流逐条命令）。 */
    fun newSerial(name: String): ThreadPoolExecutor =
        ThreadPoolExecutor(
            1, 1, 60, TimeUnit.SECONDS,
            LinkedBlockingQueue(256), daemonFactory(name),
            callerRuns(name)).apply {
                allowCoreThreadTimeOut(true)
            }

    /** 独立定时池（看门狗/空闲释放各自一条，互不堵）。 */
    fun newScheduled(name: String): ScheduledExecutorService =
        ScheduledThreadPoolExecutor(1, daemonFactory(name)).apply {
            removeOnCancelPolicy = true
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
        callerRuns(name)).apply {
            allowCoreThreadTimeOut(true)
        }

    /** 队列满：调用方自己跑（背压），不丢任务；记一笔方便定位洪泛。 */
    private fun callerRuns(name: String): RejectedExecutionHandler =
        RejectedExecutionHandler { r, _ ->
            AppLog.log("线程", name + " 队列满，调用方自跑")
            r.run()
        }
}
