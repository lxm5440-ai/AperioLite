package com.xlm.aperiolite.core

/**
 * 直通加速第一档纯逻辑（可单测）：自适应轮询节奏、断线退避、
 * 心跳是否到期、已执行指令账本裁剪、三态回执判定。
 * 不碰网络/存储：调用方把状态喂进来，按返回节奏睡/探活/落盘。
 *
 * 节奏原则（双档自适应，2026-12-21 用户采纳）：热档——前台
 * 或收到/执行指令后 5 分钟内约 1 秒一轮（防缓存直拉），连续直控跟得上；
 * 冷档——超过 5 分钟没动静退到 15→30 秒省电省配额；已知有
 * 待执行指令仍 1 秒一轮尽快办。断线指数退避封顶 60 秒。
 * 轮询本身是 ETag/Last-Modified 条件请求（MuseRelay 缓存，
 * 304 不下载整包不解密），热档 3 秒的实际开销只是轻量探头。
 * 长连接推送（新外部服务）不在此档，见 docs/relay-accel.md
 * 待用户批准项。
 */
object RelayPollSchedule {
    const val ACTIVE_MS = 1_000L
    const val HOT_MS = 1_000L
    const val HOT_WINDOW_MS = 5 * 60_000L
    // 兼容旧名：热档窗口（原 60 秒，2026-12-21 拉长到 5 分钟）
    const val RECENT_WINDOW_MS = HOT_WINDOW_MS
    const val MAX_IDLE_MS = 30_000L
    const val MAX_BACKOFF_MS = 60_000L
    private val COLD_RAMP = longArrayOf(15_000, 30_000)

    /**
     * 下一轮睡多久。
     * @param foreground AP 在前台
     * @param pending 队列里有待执行指令
     * @param msSinceActivity 距上次有动静（执行完/前台回来）毫秒
     * @param idleStreak 连续空闲轮数（有动静清零）
     * @param failStreak 连续同步失败轮数（成功清零）
     */
    fun nextDelayMs(foreground: Boolean, pending: Boolean,
                    msSinceActivity: Long, idleStreak: Int,
                    failStreak: Int): Long {
        if (failStreak > 0) {
            // 2,4,8,16,32,60 秒封顶；有待执行也先退避，
            // 网络没恢复时 1 秒一轮只是费电刷请求
            val shift = minOf(failStreak - 1, 5)
            return minOf(2_000L shl shift, MAX_BACKOFF_MS)
        }
        if (pending) return ACTIVE_MS
        if (foreground ||
            msSinceActivity in 0 until HOT_WINDOW_MS) {
            return HOT_MS
        }
        val idx = idleStreak.coerceIn(0, COLD_RAMP.lastIndex)
        return COLD_RAMP[idx]
    }

    /** 心跳探活间隔：前台 30 秒、后台 60 秒；探活=条件请求本身。 */
    fun heartbeatIntervalMs(foreground: Boolean): Long =
        if (foreground) 30_000L else 60_000L

    fun heartbeatDue(lastProbeAt: Long, now: Long,
                     foreground: Boolean): Boolean =
        lastProbeAt <= 0 || now - lastProbeAt >=
            heartbeatIntervalMs(foreground)
}

/**
 * 已执行指令账本（防重复执行复查）：指令 id 落本地账本，
 * 即使队列被裁剪/合并把终局任务冲掉，同一 id 再出现也不重跑。
 * 只留最近 [MAX] 条，FIFO 裁剪；纯逻辑，存储在 Store。
 */
object ExecutedLedger {
    const val MAX = 200

    fun contains(ids: List<String>, id: String): Boolean =
        id.isNotEmpty() && id in ids

    /** 加入并裁剪；已在账本原样返回（不重复记）。 */
    fun add(ids: List<String>, id: String): List<String> {
        if (id.isEmpty() || id in ids) return ids
        val out = ids + id
        return if (out.size <= MAX) out
        else out.subList(out.size - MAX, out.size)
    }
}

/**
 * 三态回执：已收到 → 已执行 → 已验证。
 * 已验证不是自称：执行完回读落盘的任务，状态与回执条数对得上
 * 才算验证通过；对不上停在已执行并写明原因，不假装验证。
 */
object ReceiptStage {
    const val RECEIVED = "received"
    const val EXECUTED = "executed"
    const val VERIFIED = "verified"

    fun verify(expectedStatus: String, expectedReceipts: Int,
               readBackStatus: String,
               readBackReceipts: Int): Boolean =
        expectedStatus.isNotEmpty() &&
            readBackStatus == expectedStatus &&
            readBackReceipts == expectedReceipts
}
