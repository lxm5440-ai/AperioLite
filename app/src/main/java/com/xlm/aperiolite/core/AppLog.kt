package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.LogRedact
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
        val cleanTag = tag.replace(Regex("[\\r\\n\\s]+"), " ")
            .trim().take(24).ifEmpty { "app" }
        val cleanMsg = LogRedact.redact(message)
            .replace(Regex("[\\r\\n]+"), " ").trim()
            .take(MAX_ENTRY_CHARS)
        if (cleanMsg.isEmpty()) return
        val line = SimpleDateFormat("M月d日 HH:mm:ss", Locale.CHINA)
            .format(Date()) + " [" + cleanTag + "] " + cleanMsg
        synchronized(lock) {
            entries.addLast(line)
            while (entries.size > MAX_ENTRIES) entries.removeFirst()
        }
    }

    /** 快照（旧到新），界面读不直接碰内部缓冲。 */
    fun snapshot(): List<String> = synchronized(lock) { entries.toList() }

    fun exportText(): String = snapshot().joinToString("\n")

    fun clear() = synchronized(lock) { entries.clear() }
}
