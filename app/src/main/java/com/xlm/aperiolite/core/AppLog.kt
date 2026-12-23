package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.LogRedact
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexAppLog1 by lazy { Regex("[\\r\\n\\s]+") }
private val cachedRegexAppLog2 by lazy { Regex("[\\r\\n]+") }

/**
 * 应用运行日志：内存环形缓冲（只留最近 [MAX_ENTRIES] 条，
 * 满了顶掉最旧的），每条写入前先脱敏（[LogRedact]）并限长，
 * 导出/展示都不带密钥。只存内存不落盘：进程重启清空，
 * 崩溃留底走 CrashLog，任务成败留痕走 TaskLog/TaskLearning。
 *
 * 用法：各处 AppLog.log("节点", "已开启 …")，界面/导出读
 * [snapshot] / [exportText]。tag 只放模块名，不放用户内容。
 */
object AppLog {
    const val MAX_ENTRIES = 500
    private const val MAX_ENTRY_CHARS = 500

    private val lock = Any()
    private val entries = ArrayDeque<String>()

    fun log(tag: String, message: String) {
        val cleanTag = tag.replace(cachedRegexAppLog1, " ")
            .trim().take(24).ifEmpty { "app" }
        val cleanMsg = LogRedact.redact(message)
            .replace(cachedRegexAppLog2, " ").trim()
            .take(MAX_ENTRY_CHARS)
        if (cleanMsg.isEmpty()) return
        val line = SimpleDateFormat("M月d日 HH:mm:ss", Locale.CHINA)
            .format(Date()) + " [" + cleanTag + "] " + cleanMsg
        synchronized(lock) {
            entries.addLast(line)
            while (entries.size > MAX_ENTRIES) entries.removeFirst()
        }
    }

    // 静默吞异常的节流表：同模块+同类+同消息 60 秒内只记
    // 一条，重复次数攒着下条带上。清理类失败（关 socket/
    // 停播放器）本来就常发生，不节流会把 500 条环形缓冲
    // 刷满、把真问题顶掉。表封顶，满了清掉最旧的键。
    private const val SWALLOW_THROTTLE_MS = 60_000L
    private const val SWALLOW_KEYS_MAX = 128
    private val swallowSeen = LinkedHashMap<String, Long>()
    private val swallowSuppressed = HashMap<String, Int>()

    /**
     * 以前静默吞掉的异常统一记这里（2026-12-23 瘦身收口）：
     * 空 catch / 结果被丢弃的 runCatching 改走本入口，
     * 行为不变（仍吞、仍走原回退），只是留痕可查。
     * 只记异常类名+限长消息，消息仍过 [log] 的脱敏；
     * tag 只放模块名。OutOfMemoryError 不记：内存已爆时
     * 再拼字符串只会雪上加霜，调用方原样吞的语义不变。
     * 本函数绝不抛异常，也不许用 runCatching 实现自己
     * （会递归）；节流判定在脱敏/格式化之前做，热路径
     * 重复失败只付一次查表代价。
     */
    fun swallowed(tag: String, error: Throwable,
                  now: Long = System.currentTimeMillis()) {
        // 永不抛：它站在清理/回退路径上，日志自己出错
        // 绝不能把原回退打断（那就从留痕变制造故障）
        try {
            swallowedInner(tag, error, now)
        } catch (_: Throwable) {
            // 日志层自身失败无处可记，静默是唯一选择
        }
    }

    private fun swallowedInner(tag: String, error: Throwable,
                               now: Long) {
        if (error is OutOfMemoryError) return
        val msg = (error.message ?: "").take(160)
        val key = tag + "|" + error.javaClass.name + "|" + msg
        var suppressed = 0
        synchronized(lock) {
            val last = swallowSeen[key]
            if (last != null && now - last in 0 until
                    SWALLOW_THROTTLE_MS) {
                swallowSuppressed[key] =
                    (swallowSuppressed[key] ?: 0) + 1
                return
            }
            suppressed = swallowSuppressed.remove(key) ?: 0
            swallowSeen[key] = now
            while (swallowSeen.size > SWALLOW_KEYS_MAX) {
                val eldest = swallowSeen.keys.first()
                swallowSeen.remove(eldest)
                swallowSuppressed.remove(eldest)
            }
        }
        log(tag, "忽略异常 " + error.javaClass.simpleName +
            (if (msg.isEmpty()) "" else "：" + msg) +
            (if (suppressed > 0)
                "（此前同类已节流 " + suppressed + " 次）"
            else ""))
    }

    /** 快照（旧到新），界面读不直接碰内部缓冲。 */
    fun snapshot(): List<String> = synchronized(lock) { entries.toList() }

    fun exportText(): String = snapshot().joinToString("\n")

    fun clear() = synchronized(lock) {
        entries.clear()
        swallowSeen.clear()
        swallowSuppressed.clear()
    }
}
