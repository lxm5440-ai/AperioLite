package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.CleanupReport
import com.xlm.aperiolite.data.LongTermMemoryEntry
import com.xlm.aperiolite.data.LongTermMemorySystem
import com.xlm.aperiolite.data.MemoryCategory
import com.xlm.aperiolite.data.Part2CheckpointStore
import com.xlm.aperiolite.data.Part2MemoryFileStore

/**
 * 供 Compose / ViewModel 绑定的无 UI 框架依赖状态快照与控制器。
 * 保持纯 Kotlin 数据结构，不强绑任何 Compose 版本，可直接接入现有界面层。
 */
data class Part2MemoryCardItem(
    val id: String,
    val category: MemoryCategory,
    val content: String,
    val importance: Double,
    val confidence: Double,
    val source: String,
    val updatedAtMs: Long,
    val tags: Set<String>
)

data class Part2CheckpointCardItem(
    val taskId: String,
    val goal: String,
    val completedCount: Int,
    val totalCount: Int,
    val replanCount: Int,
    val lastEventType: String,
    val lastUpdatedMs: Long
)

data class Part2UiState(
    val memories: List<Part2MemoryCardItem> = emptyList(),
    val checkpoints: List<Part2CheckpointCardItem> = emptyList(),
    val activeProgress: AgentProgress? = null,
    val lastTrace: List<AgentTraceEvent> = emptyList(),
    val lastStatus: AgentRunStatus? = null,
    val lastSummary: String = ""
)

class Part2UiController(
    private val memory: LongTermMemorySystem,
    private val memoryStore: Part2MemoryFileStore? = null,
    private val checkpointStore: Part2CheckpointStore? = null,
    private val coordinator: Part2MemoryAgentCoordinator? = null
) {
    private var lastProgress: AgentProgress? = null
    private var lastTrace: List<AgentTraceEvent> = emptyList()
    private var lastStatus: AgentRunStatus? = null
    private var lastSummary: String = ""

    fun onProgressUpdate(progress: AgentProgress): Part2UiState {
        lastProgress = progress
        return snapshot()
    }

    fun snapshot(query: String = "", category: MemoryCategory? = null): Part2UiState {
        val rawMemories = if (query.isBlank()) {
            memory.activeEntries().filter { category == null || it.category == category }
        } else {
            val cats = category?.let { setOf(it) }
            memory.search(query, limit = 50, categories = cats, recordAccess = false).map { it.entry }
        }
        val memCards = rawMemories.map { it.toCard() }
        val cpCards = checkpointStore?.listAll().orEmpty().map { cp ->
            val lastEv = cp.trace.lastOrNull()
            Part2CheckpointCardItem(
                taskId = cp.taskId,
                goal = cp.goal,
                completedCount = cp.completedStepIds.size,
                totalCount = cp.plan.steps.size,
                replanCount = cp.replanCount,
                lastEventType = lastEv?.eventType ?: "SAVED",
                lastUpdatedMs = lastEv?.timestampMs ?: 0L
            )
        }
        return Part2UiState(
            memories = memCards,
            checkpoints = cpCards,
            activeProgress = lastProgress,
            lastTrace = lastTrace,
            lastStatus = lastStatus,
            lastSummary = lastSummary
        )
    }

    fun correctMemory(targetId: String, newContent: String): Result<LongTermMemoryEntry> {
        val res = memory.correct(targetId, newContent)
        if (res.isSuccess) memoryStore?.save(memory)
        return res
    }

    fun forgetMemory(targetId: String): Boolean {
        val ok = memory.forget(targetId)
        if (ok) memoryStore?.save(memory)
        return ok
    }

    fun cleanupMemories(maxAgeMs: Long = 90L * 24 * 60 * 60 * 1000L): CleanupReport {
        val report = memory.cleanup(maxAgeMs = maxAgeMs)
        if (report.removedForgotten > 0 || report.removedLowValue > 0) {
            memoryStore?.save(memory)
        }
        return report
    }

    fun deleteCheckpoint(taskId: String): Boolean =
        checkpointStore?.delete(taskId) ?: false

    fun resumeCheckpoint(taskId: String, cancelSignal: Part2CancelSignal? = null): AgentRunResult? {
        val res = coordinator?.resumeTask(taskId, cancelSignal) ?: return null
        lastStatus = res.status
        lastSummary = res.summary
        lastTrace = res.checkpoint.trace
        return res
    }

    private fun LongTermMemoryEntry.toCard() = Part2MemoryCardItem(
        id = id,
        category = category,
        content = content,
        importance = importance,
        confidence = confidence,
        source = source,
        updatedAtMs = updatedAtMs,
        tags = tags
    )
}
