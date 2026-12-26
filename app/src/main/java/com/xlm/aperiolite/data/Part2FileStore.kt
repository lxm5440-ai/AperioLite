package com.xlm.aperiolite.data

import com.xlm.aperiolite.core.AgentCheckpoint
import com.xlm.aperiolite.core.AtomicFileWriter
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * 第二部分本地文件持久化仓库（不修改第一部分 Store.kt）。
 * 使用纯 java.io.File 实现，Android 端可直接传入 context.filesDir/part2，
 * 单元测试可直接传入临时目录。
 */
class Part2MemoryFileStore(
    private val storageDir: File,
    private val fileName: String = "long_term_memory_v1.json"
) {
    private val targetFile: File
        get() = File(storageDir, fileName)

    fun exists(): Boolean = targetFile.isFile

    /** 原子写入长期记忆 JSON（先写临时文件再替换，避免进程中断写坏主文件）。 */
    fun save(memory: LongTermMemorySystem): Result<File> = runCatching {
        if (!storageDir.exists()) storageDir.mkdirs()
        val dest = targetFile
        val payload = memory.exportJson()
        AtomicFileWriter.writeText(dest, payload).getOrThrow()
        dest
    }

    /** 从本地备份加载记忆；若文件损坏则重命名为 .corrupt 备份并返回失败报告。 */
    fun loadInto(memory: LongTermMemorySystem): MemoryImportReport {
        val file = targetFile
        if (!file.isFile) {
            return MemoryImportReport(0, 0, 0, 0, compatible = true, warning = "未找到本地记忆备份文件")
        }
        val raw = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrElse { e ->
            return MemoryImportReport(0, 0, 0, 1, compatible = false, warning = "读取备份失败: ${e.message}")
        }
        val report = memory.importJson(raw)
        if (!report.compatible) {
            val backup = File(storageDir, "$fileName.corrupt")
            val backupResult = runCatching {
                file.copyTo(backup, overwrite = true)
            }
            if (backupResult.isFailure) {
                val detail = backupResult.exceptionOrNull()?.message ?: "未知原因"
                val warning = listOf(
                    report.warning.takeIf { it.isNotBlank() },
                    "损坏备份创建失败：$detail"
                ).filterNotNull().joinToString("；")
                return report.copy(warning = warning)
            }
        }
        return report
    }
}

/** 供 AgentSupervisor 可选注入的断点持久化抽象。 */
interface Part2CheckpointStore {
    fun save(checkpoint: AgentCheckpoint): Result<Unit>
    fun load(taskId: String): AgentCheckpoint?
    fun listAll(): List<AgentCheckpoint>
    fun delete(taskId: String): Boolean
}

class Part2CheckpointFileStore(
    private val storageDir: File
) : Part2CheckpointStore {

    private fun fileFor(taskId: String): File {
        val safe = sanitizeTaskId(taskId)
        return File(storageDir, "cp_$safe.json")
    }

    override fun save(checkpoint: AgentCheckpoint): Result<Unit> = runCatching {
        if (!storageDir.exists()) storageDir.mkdirs()
        val dest = fileFor(checkpoint.taskId)
        val json = checkpoint.toJson()
        AtomicFileWriter.writeText(dest, json).getOrThrow()
    }

    override fun load(taskId: String): AgentCheckpoint? {
        val file = fileFor(taskId)
        if (!file.isFile) return null
        val raw = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        return AgentCheckpoint.fromJson(raw)
    }

    override fun listAll(): List<AgentCheckpoint> {
        if (!storageDir.isDirectory) return emptyList()
        val files = storageDir.listFiles { f -> f.isFile && f.name.startsWith("cp_") && f.name.endsWith(".json") }
            ?: return emptyList()
        return files.mapNotNull { f ->
            val raw = runCatching { f.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return@mapNotNull null
            AgentCheckpoint.fromJson(raw)
        }.sortedByDescending { cp ->
            cp.trace.maxOfOrNull { it.timestampMs } ?: 0L
        }
    }

    override fun delete(taskId: String): Boolean {
        val file = fileFor(taskId)
        return if (file.exists()) file.delete() else false
    }

    /** 清理超过 maxAgeMs 且长时间无更新的旧断点文件，返回删除数量。 */
    fun pruneOlderThan(maxAgeMs: Long, nowMs: Long = System.currentTimeMillis()): Int {
        if (!storageDir.isDirectory) return 0
        val files = storageDir.listFiles { f -> f.isFile && f.name.startsWith("cp_") && f.name.endsWith(".json") }
            ?: return 0
        var removed = 0
        for (f in files) {
            if ((nowMs - f.lastModified()) > maxAgeMs && f.delete()) {
                removed++
            }
        }
        return removed
    }

    private fun sanitizeTaskId(taskId: String): String {
        val cleaned = taskId.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.')
            .take(80)
        return if (cleaned.isBlank()) "unknown_task" else cleaned
    }
}
