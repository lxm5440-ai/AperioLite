package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.LogRedact

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexTaskLog1 by lazy { Regex("[\\r\\n]+") }

// 2026-12-23 重架构第一步：自 Core.kt 机械搬移（同包，行为不变）。

/** 任务日志：工作区展示，封顶防无限涨；learnHint 供以后同类任务改进。 */
object TaskLog {
    private const val MAX = 100
    private val entries = mutableListOf<String>()
    /** 持久化回调由界面层注入（存本地），重启不丢；核心不直接碰存储。 */
    var onChange: ((List<String>) -> Unit)? = null
    @Synchronized
    fun restore(saved: List<String>) {
        // 旧持久化日志可能带密钥原文，恢复进内存时先脱敏
        entries.clear()
        entries += saved.takeLast(MAX).map { LogRedact.redact(it) }
    }
    fun clear() {
        synchronized(this) { entries.clear() }
        try { onChange?.invoke(emptyList()) } catch (e: Exception) { AppLog.swallowed("TaskLog", e) }
    }
    fun log(s: String) {
        val snap: List<String>
        synchronized(this) {
            // 用户原话可能带换行和密钥：脱敏后一行一条，压空格封顶
            entries += java.text.SimpleDateFormat("M月d日 HH:mm", java.util.Locale.CHINA).format(java.util.Date()) + " " + LogRedact.redact(s).replace(cachedRegexTaskLog1, " ").take(200)
            while (entries.size > MAX) entries.removeAt(0)
            snap = entries.toList()
        }
        // 存盘回调放锁外：回调里写文件慢，不能堵住别的线程记日志
        try { onChange?.invoke(snap) } catch (e: Exception) { AppLog.swallowed("TaskLog", e) }
        AppLog.log("任务", s)
    }
    /** 界面读快照，不直接碰内部列表，避免边写边读。 */
    @Synchronized fun snapshot(): List<String> = entries.toList()
    fun learnHint(): String = TaskLearning.hintFor("")
}

data class TaskRecord(
    val toolName: String,
    val intent: String,
    val ok: Boolean,
    val detail: String,
    val at: Long,
    // 记忆 v2（学 Mimir 的 App×功能域经验）：旧记录缺字段也能读，
    // 恢复时按工具/说法补推导，不编造具体应用。
    val appPackage: String = "",
    val domain: String = "",
    val verified: Boolean = false,
    val confidence: Int = 0,
    val misuseCount: Int = 0,
    val enabled: Boolean = true,
    val lastVerifiedAt: Long = 0L
)
