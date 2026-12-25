package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.LongTermMemorySystem
import com.xlm.aperiolite.data.MemoryCategory
import com.xlm.aperiolite.data.Part2CheckpointStore
import com.xlm.aperiolite.data.Part2MemoryFileStore

/**
 * 记忆与 Agent 协同门面（第二部分统一入口）：
 * 1. 从长期记忆检索相关偏好与任务经验并注入规划上下文；
 * 2. 交由 AgentPlanner 生成计划、AgentSupervisor 自主执行与监督；
 * 3. 任务完成后仅把「已核验成功」的结果沉淀为 TASK_EXPERIENCE 记忆，
 *    绝不将不可信工具输出写入用户偏好或个人档案；
 * 4. 可选自动挂载 Part2MemoryFileStore / Part2CheckpointStore 实现跨重启恢复。
 */
class Part2MemoryAgentCoordinator(
    private val memory: LongTermMemorySystem,
    private val planner: AgentPlanner,
    private val supervisor: AgentSupervisor,
    private val memoryFileStore: Part2MemoryFileStore? = null,
    private val checkpointStore: Part2CheckpointStore? = null
) {
    /** 从本地文件恢复长期记忆（启动时调用一次）。 */
    fun loadPersistedMemory() {
        memoryFileStore?.loadInto(memory)
    }

    fun runGoal(
        goal: String,
        cancelSignal: Part2CancelSignal? = null
    ): AgentRunResult {
        // 先从用户输入中提取安全偏好（内部自动过滤敏感信息）
        val extracted = memory.extractFromUserUtterance(goal)

        val memoryContext = memory.buildContextBlock(goal, maxChars = 900, limit = 6)
        val plan = planner.createPlan(goal, memoryContext = memoryContext)
        val result = supervisor.execute(plan, memoryContext = memoryContext, cancelSignal = cancelSignal)

        var memoryChanged = extracted.isNotEmpty()
        if (rememberVerifiedExperience(goal, result)) memoryChanged = true
        if (memoryChanged) {
            memoryFileStore?.save(memory)
        }
        return result
    }

    fun resumeFromCheckpoint(
        checkpointJson: String,
        cancelSignal: Part2CancelSignal? = null
    ): AgentRunResult? {
        val cp = AgentCheckpoint.fromJson(checkpointJson) ?: return null
        val memoryContext = memory.buildContextBlock(cp.goal, maxChars = 900, limit = 6)
        val result = supervisor.resume(cp, memoryContext = memoryContext, cancelSignal = cancelSignal)
        if (rememberVerifiedExperience(cp.goal, result)) memoryFileStore?.save(memory)
        return result
    }

    /** 列出所有可恢复的持久化断点（需要注入 checkpointStore）。 */
    fun listResumableCheckpoints(): List<AgentCheckpoint> =
        checkpointStore?.listAll().orEmpty()

    /** 按 taskId 从持久化存储恢复任务执行。 */
    fun resumeTask(
        taskId: String,
        cancelSignal: Part2CancelSignal? = null
    ): AgentRunResult? {
        val cp = checkpointStore?.load(taskId) ?: return null
        val memoryContext = memory.buildContextBlock(cp.goal, maxChars = 900, limit = 6)
        val result = supervisor.resume(cp, memoryContext = memoryContext, cancelSignal = cancelSignal)
        if (rememberVerifiedExperience(cp.goal, result)) memoryFileStore?.save(memory)
        return result
    }

    /**
     * 只有监督器确认 COMPLETED 且 verifiedCompletion=true 才沉淀经验；
     * runGoal 与跨重启 resume 共用同一规则，避免恢复完成后漏记。
     */
    private fun rememberVerifiedExperience(goal: String, result: AgentRunResult): Boolean {
        if (result.status != AgentRunStatus.COMPLETED || !result.verifiedCompletion) return false
        val usedTools = result.checkpoint.trace
            .filter { it.eventType == "SUCCEEDED" && it.toolName.isNotBlank() }
            .map { it.toolName }
            .distinct()
            .joinToString(", ")
        val expContent = "目标「${goal.take(60)}」已通过 [${usedTools}] 完成（重规划 ${result.checkpoint.replanCount} 次）"
        return memory.upsert(
            category = MemoryCategory.TASK_EXPERIENCE,
            key = "exp_${goal.take(18)}",
            content = expContent,
            importance = 0.65,
            confidence = 0.9,
            source = "agent_verified",
            tags = setOf("task_experience")
        ).isSuccess
    }
}
