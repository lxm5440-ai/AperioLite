package com.xlm.aperiolite.data

import java.util.concurrent.atomic.AtomicLong

/**
 * 恢复门闩（RestoreGate）+ 代次（epoch）。
 *
 * 恢复备份是整套覆盖：恢复进行中、或恢复前就已开始的旧操作
 * （发消息等回复、工具执行、自动备份、保存历史）如果在恢复后
 * 才落盘/上传，会把刚恢复的数据盖回旧的。以前只靠界面层自觉，
 * 后台线程（自动备份 Worker、工具队列、唤醒窗保存）没人拦。
 *
 * 规则：
 * - [beginRestore] 抢门闩并推进 epoch：抢到才许恢复，抢不到
 *   说明已有恢复在跑，调用方明说失败、不并发恢复。同线程重入
 *   （界面先开门闩做下载/解密、再调 Store.importBackup）按
 *   深度计数，只在最外层推进 epoch。
 * - 长操作开始时 [capture] 记 epoch，落盘/执行下一步前
 *   [check]：epoch 变了（期间恢复过）或正在恢复，就作废
 *   旧操作，不许把旧数据写回。
 * - [endRestore] 关门闩并再推进 epoch：恢复前捕获的 epoch
 *   全部失效，恢复后新操作捕获新 epoch 照常跑。
 *
 * 入口接线（本文件只管门闩本身）：
 * - Store.importBackup 内部自动开/关门闩；
 * - Store.saveHistory/saveWorkPages 恢复中（非恢复线程）直接丢弃，
 *   带 epoch 的 saveHistory(list, epoch) 代次不对也丢弃；
 * - 工具入口 runToolSafely / 工具队列每件开跑前查；
 * - AutoBackupWorker 入口和上传前查；
 * - 聊天发送入口在 ui/MainActivity：发送前 capture、回复落盘前
 *   check，Store 已留 beginRestore/endRestore/restoreEpoch/
 *   isRestoring/canWriteAfterRestore API 给界面接（见汇报）。
 */
object RestoreGate {
    private val epochRef = AtomicLong(0)
    private val lock = Any()
    private var ownerThreadId = -1L
    private var depth = 0
    private var tokenSeq = 0L
    private var activeToken = 0L

    /** 当前代次。恢复开始和结束各推进一次。 */
    val epoch: Long get() = epochRef.get()

    /** 是否正在恢复（任何线程）。 */
    val isRestoring: Boolean get() = synchronized(lock) { depth > 0 }

    /** 当前线程是不是恢复的持有者（恢复线程自己的写入不拦）。 */
    fun isRestoreOwner(): Boolean = synchronized(lock) {
        depth > 0 && ownerThreadId == Thread.currentThread().id
    }

    /**
     * 开门闩：成功返回令牌（endRestore 时原样交回），
     * 已有别的线程在恢复返回 null。同线程重入返回同一令牌。
     */
    fun beginRestore(): Long? = synchronized(lock) {
        val me = Thread.currentThread().id
        if (depth > 0) {
            if (ownerThreadId != me) return null
            depth++
            return activeToken
        }
        depth = 1
        ownerThreadId = me
        activeToken = ++tokenSeq
        epochRef.incrementAndGet()
        activeToken
    }

    /** 关门闩：令牌不对/不是持有者线程直接忽略，不误开别人的门。 */
    fun endRestore(token: Long) {
        synchronized(lock) {
            if (depth <= 0 || token != activeToken ||
                ownerThreadId != Thread.currentThread().id) return
            depth--
            if (depth == 0) {
                ownerThreadId = -1L
                activeToken = 0L
                epochRef.incrementAndGet()
            }
        }
    }

    /** 长操作开始时捕获代次，落盘前用 [check] 核对。 */
    fun capture(): Long = epochRef.get()

    /**
     * 捕获的代次还有效吗：没在恢复、代次没变才有效。
     * 恢复线程自己查自己捕获的代次也算无效（恢复中不该有
     * 普通写入），恢复内部写入走各自的直写路径不查这里。
     */
    fun check(capturedEpoch: Long): Boolean =
        !isRestoring && capturedEpoch == epochRef.get()

    /** 现在能不能做普通写入（保存历史/工具/自动备份入口查）。 */
    fun canWrite(): Boolean = !isRestoring || isRestoreOwner()

    /** 恢复中被拦下时给用户看的明说（不假装已执行/已保存）。 */
    const val BLOCKED_TEXT = "正在恢复备份，这一步未执行；恢复完成后再试"
}
