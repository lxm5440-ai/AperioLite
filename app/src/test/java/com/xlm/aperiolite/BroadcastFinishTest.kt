package com.xlm.aperiolite

import com.xlm.aperiolite.core.OnceFinisher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * goAsync 只放行一次：回调与兜底超时都 finish 时，
 * 第二次必须在本进程里就变空操作，不能排进系统队列崩
 * 「Broadcast already finished」（2026-12-17 真机崩溃）。
 */
class BroadcastFinishTest {

    @Test fun secondFinishIsNoOp() {
        val calls = AtomicInteger(0)
        val finisher = OnceFinisher { calls.incrementAndGet() }
        assertTrue(finisher.finish())
        assertFalse(finisher.finish())
        assertFalse(finisher.finish())
        assertEquals(1, calls.get())
        assertTrue(finisher.finished)
    }

    @Test fun concurrentFinishRunsOnce() {
        val calls = AtomicInteger(0)
        val finisher = OnceFinisher { calls.incrementAndGet() }
        val pool = Executors.newFixedThreadPool(8)
        val latch = CountDownLatch(64)
        repeat(64) {
            pool.execute {
                finisher.finish()
                latch.countDown()
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals(1, calls.get())
    }

    @Test fun throwingActionStillCountsAsFinished() {
        val calls = AtomicInteger(0)
        val finisher = OnceFinisher {
            calls.incrementAndGet()
            throw IllegalStateException("模拟 finish 同步失败")
        }
        // 同步失败被兜住，且不许重试第二次
        assertTrue(finisher.finish())
        assertFalse(finisher.finish())
        assertEquals(1, calls.get())
    }
}
