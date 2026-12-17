package com.xlm.aperiolite

import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 共享线程池：launch 真跑、异常不崩只记日志、线程命名守护、串行有序。 */
class AppExecutorsTest {

    @Test fun launchRunsOnNamedDaemonThread() {
        val latch = CountDownLatch(1)
        val name = AtomicReference("")
        val daemon = AtomicReference(false)
        AppExecutors.launch("test") {
            name.set(Thread.currentThread().name)
            daemon.set(Thread.currentThread().isDaemon)
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertTrue(name.get().startsWith("ap2-io-"))
        assertTrue(daemon.get())
    }

    @Test fun launchFailureLoggedNotThrown() {
        AppLog.clear()
        val latch = CountDownLatch(1)
        AppExecutors.launch("test-boom") {
            latch.countDown()
            throw IllegalStateException("模拟后台失败")
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        // 等日志落进去（异常处理在任务线程内紧随其后）
        var found = false
        repeat(50) {
            if (AppLog.snapshot().any { it.contains("test-boom") }) {
                found = true; return@repeat
            }
            Thread.sleep(20)
        }
        assertTrue(found)
        // 池还活着：失败后新任务照常跑
        val latch2 = CountDownLatch(1)
        AppExecutors.launch("test") { latch2.countDown() }
        assertTrue(latch2.await(5, TimeUnit.SECONDS))
    }

    @Test fun serialRunsInOrder() {
        val order = mutableListOf<Int>()
        val latch = CountDownLatch(20)
        repeat(20) { i ->
            AppExecutors.serial.execute {
                synchronized(order) { order += i }
                latch.countDown()
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals((0 until 20).toList(), synchronized(order) { order.toList() })
    }

    @Test fun disposablePoolsNamedAndShutdown() {
        val fixed = AppExecutors.newFixed(2, "ap2-test-fixed")
        val name = fixed.submit<String> { Thread.currentThread().name }
            .get(5, TimeUnit.SECONDS)
        assertTrue(name.startsWith("ap2-test-fixed-"))
        fixed.shutdownNow()
        val serial = AppExecutors.newSerial("ap2-test-serial")
        assertEquals(42, serial.submit<Int> { 42 }.get(5, TimeUnit.SECONDS))
        serial.shutdownNow()
    }
}
