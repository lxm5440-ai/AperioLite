package com.xlm.aperiolite.data

import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.AtomicFileStore
import java.io.File
import java.io.FileOutputStream
import org.json.JSONArray
import org.json.JSONObject

// 任务日志存取（2026-12-24 修复批从 Store.kt 拆出，巨型文件
// 棘轮 3760）：扩展函数，字段走 internal、companion 状态
// （锁/快照/上限）以 Store. 限定引用，表达式与文案原文未动。
// 调用方在 ui 包需 import saveTaskLog/loadTaskLog。

/**
 * 任务日志存 filesDir/task_log.jsonl（一行一条 {"t":...}），
 * 不再塞 SharedPreferences 整串。内存里仍只留最近 100 条
 * （TaskLog 上限），文件靠增量追加攒历史，超过 256KB 轮转到
 * task_log.1.jsonl（只留一份旧的），总占用封顶约 512KB。
 * API 不变：save 传全量快照、load 返回最近 100 条。
 * [replace]=true 整份换掉（备份导入用），不走增量。
 */
fun Store.saveTaskLog(list: List<String>, replace: Boolean = false): Boolean {
    return try {
        val clean = list.filter { it.isNotBlank() }
            .map { LogRedact.redact(it).take(500) }.takeLast(100)
        synchronized(Store.taskLogLock) {
            val cur = taskLogFile()
            val old = taskLogRotatedFile()
            if (clean.isEmpty()) {
                // 清空连轮转旧文件和旧版 sp 一起清，不许复活；
                // 删不掉就如实报失败、快照不推进，免得下次
                // 增量计算以为已清、旧日志又冒出来对不上
                runCatching { cur.delete() }.onFailure { AppLog.swallowed("Store", it) }
                runCatching { old.delete() }.onFailure { AppLog.swallowed("Store", it) }
                if (cur.exists() || old.exists()) return false
                sp.edit().remove("task_log").apply()
                Store.lastTaskLogSnapshot = emptyList()
                return true
            }
            val last = Store.lastTaskLogSnapshot
            if (replace || last == null) {
                if (replace) runCatching { old.delete() }.onFailure { AppLog.swallowed("Store", it) }
                val ok = atomicWriteFile(cur, taskLogLines(clean)
                    .toByteArray(Charsets.UTF_8))
                if (ok) Store.lastTaskLogSnapshot = clean
                return ok
            }
            // 增量：快照 = (上次快照 + 新条目) 截尾 100，
            // 上次后缀与本次前缀的最大重叠之后就是新条目
            var overlap = minOf(last.size, clean.size)
            while (overlap > 0 &&
                last.takeLast(overlap) != clean.take(overlap))
                overlap--
            val fresh = clean.drop(overlap)
            if (fresh.isEmpty()) {
                Store.lastTaskLogSnapshot = clean
                return true
            }
            if (cur.length() > Store.TASK_LOG_MAX_BYTES)
                rotateTaskLogLocked()
            FileOutputStream(cur, true).use { out ->
                out.write(taskLogLines(fresh)
                    .toByteArray(Charsets.UTF_8))
                out.flush()
                runCatching { out.fd.sync() }.onFailure { AppLog.swallowed("Store", it) }
            }
            // 快照在追加写成功之后才推进：以前先推进再写，
            // 写失败这批条目被当已存，下次增量算不出它们，
            // 永久丢且无声
            Store.lastTaskLogSnapshot = clean
            if (cur.length() > Store.TASK_LOG_MAX_BYTES)
                rotateTaskLogLocked()
        }
        true
    } catch (apErr: Exception) { AppLog.swallowed("Store", apErr); false }
}

fun Store.loadTaskLog(): List<String> = try {
    synchronized(Store.taskLogLock) {
        val out = mutableListOf<String>()
        listOf(taskLogRotatedFile(), taskLogFile()).forEach { f ->
            if (f.isFile) {
                f.readLines(Charsets.UTF_8).forEach { line ->
                    val t = runCatching {
                        JSONObject(line).opt("t") as? String
                    }.getOrNull() ?: line.trim()
                        .takeIf { it.isNotEmpty() && !it.startsWith("{") }
                    if (!t.isNullOrBlank()) out += LogRedact.redact(t).take(500)
                }
            }
        }
        if (out.isEmpty()) {
            // 旧版 SharedPreferences 整串迁移到 jsonl，一次性
            val legacy = str("task_log", "[]")
            val a = runCatching { JSONArray(legacy) }
                .getOrDefault(JSONArray())
            for (i in 0 until a.length()) {
                (a.opt(i) as? String)?.takeIf { it.isNotBlank() }
                    ?.let { out += LogRedact.redact(it).take(500) }
            }
            if (out.isNotEmpty()) {
                atomicWriteFile(taskLogFile(),
                    taskLogLines(out.takeLast(100))
                        .toByteArray(Charsets.UTF_8))
                sp.edit().remove("task_log").apply()
            }
        } else if (sp.contains("task_log")) {
            // 文件已是权威，旧 sp 残留清掉防清空后复活
            sp.edit().remove("task_log").apply()
        }
        val result = out.takeLast(100)
        Store.lastTaskLogSnapshot = result
        result
    }
} catch (apErr: Exception) { AppLog.swallowed("Store", apErr); emptyList() }

private fun Store.taskLogFile() = File(appCtx.filesDir, "task_log.jsonl")
private fun Store.taskLogRotatedFile() =
    File(appCtx.filesDir, "task_log.1.jsonl")


/** 轮转：当前文件改名 .1（旧 .1 丢弃），新日志从空文件续写。 */
private fun Store.rotateTaskLogLocked() {
    val cur = taskLogFile()
    val old = taskLogRotatedFile()
    runCatching { old.delete() }.onFailure { AppLog.swallowed("Store", it) }
    AtomicFileStore.renameNoOverwrite(cur, old)
}
