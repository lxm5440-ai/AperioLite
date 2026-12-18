package com.xlm.aperiolite.core

/**
 * 流式上屏节流（纯逻辑可单测）：时间+字数双门槛。
 * 以前只看时间（66/120/200/320ms），慢速滴字时每 66ms
 * 为两三个字就把整段长气泡重排版+滚动测量一次，滑动发涩；
 * 现在长回复还要攒够字数才刷（或等更久兜底不冻住），
 * 短回复照旧跟手。首批（lastFlushMs=0）立刻出，首字不延迟；
 * 收尾 flush 不走这里，尾巴不丢。
 */
internal object StreamFlushPolicy {
    fun shouldFlush(totalLen: Int, pendingLen: Int,
                    sinceLastMs: Long, lastFlushMs: Long): Boolean {
        if (pendingLen <= 0) return false
        if (lastFlushMs == 0L) return true
        val (intervalMs, minChars, maxWaitMs) = when {
            totalLen < 1500 -> Triple(66L, 1, 66L)
            totalLen < 6000 -> Triple(120L, 24, 300L)
            totalLen < 15000 -> Triple(200L, 48, 500L)
            else -> Triple(320L, 96, 800L)
        }
        return sinceLastMs >= maxWaitMs ||
            (sinceLastMs >= intervalMs && pendingLen >= minChars)
    }
}
