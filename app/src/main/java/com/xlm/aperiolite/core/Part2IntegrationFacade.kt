package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.LongTermMemorySystem
import com.xlm.aperiolite.data.Part2CheckpointFileStore
import com.xlm.aperiolite.data.Part2MemoryFileStore
import java.io.File

/**
 * 可选语义级完成核验器：
 * - 先执行 DefaultCompletionVerifier 基础规则检查；
 * - 若任何步骤声明了 expectedOutcome，再通过第一部分模型接口判定实际输出是否满足预期；
 * - 模型不可用时安全回退为基础规则结果，不阻塞任务完成。
 */
class ModelOutcomeVerifier(
    private val modelCaller: Part2ModelCaller,
    private val fallback: Part2CompletionVerifier = DefaultCompletionVerifier()
) : Part2CompletionVerifier {

    override fun verify(plan: AgentPlan, outputs: Map<String, String>): Boolean {
        if (!fallback.verify(plan, outputs)) return false
        val stepsWithExpectation = plan.steps.filter { it.expectedOutcome.isNotBlank() }
        if (stepsWithExpectation.isEmpty()) return true

        val sysPrompt = "你是结果核验器。仅回答 PASS 或 FAIL，不要输出其他文字。"
        val userPrompt = buildString {
            append("目标：").append(plan.goal).append("\n")
            for (s in stepsWithExpectation) {
                val out = outputs[s.id].orEmpty().take(300)
                append("步骤[").append(s.id).append("] 预期：").append(s.expectedOutcome)
                    .append(" | 实际输出：").append(out).append("\n")
            }
        }
        val res = modelCaller.complete(sysPrompt, userPrompt, requireJson = false).getOrNull()?.trim()?.uppercase()
            ?: return true
        return when {
            res.startsWith("PASS") -> true
            res.startsWith("FAIL") -> false
            else -> true
        }
    }
}

/**
 * 第二部分一键装配工厂：
 * 第一部分定稿后，只需传入 4 组函数适配器和应用私有目录（如 context.filesDir/part2），
 * 即可获得带持久化记忆、断点自动落盘、进度回调与核验器的完整运行时。
 */
data class Part2RuntimeBundle(
    val memory: LongTermMemorySystem,
    val memoryStore: Part2MemoryFileStore,
    val checkpointStore: Part2CheckpointFileStore,
    val planner: AgentPlanner,
    val supervisor: AgentSupervisor,
    val coordinator: Part2MemoryAgentCoordinator
)

object Part2RuntimeFactory {
    fun create(
        baseStorageDir: File,
        modelCall: (systemPrompt: String, userPrompt: String, requireJson: Boolean) -> Result<String>,
        listTools: () -> List<String>,
        executeTool: (ToolExecutionRequest) -> ToolExecutionResult,
        requestApproval: (actionTitle: String, riskReason: String, detail: String) -> Boolean,
        onProgress: ((AgentProgress) -> Unit)? = null,
        useModelVerifier: Boolean = false,
        maxReplans: Int = 2,
        maxTotalExecutions: Int = 20
    ): Part2RuntimeBundle {
        val modelCaller = object : Part2ModelCaller {
            override fun complete(systemPrompt: String, userPrompt: String, requireJson: Boolean) =
                modelCall(systemPrompt, userPrompt, requireJson)
        }
        val toolExecutor = object : Part2ToolExecutor {
            override fun listAvailableTools(): List<String> = listTools()
            override fun execute(request: ToolExecutionRequest): ToolExecutionResult = executeTool(request)
        }
        val approvalGate = object : Part2ApprovalGate {
            override fun requestApproval(actionTitle: String, riskReason: String, detail: String) =
                requestApproval(actionTitle, riskReason, detail)
        }
        val progressListener = onProgress?.let { cb ->
            object : AgentProgressListener {
                override fun onProgress(progress: AgentProgress) = cb(progress)
            }
        }
        val memory = LongTermMemorySystem()
        val memoryStore = Part2MemoryFileStore(File(baseStorageDir, "memory"))
        val checkpointStore = Part2CheckpointFileStore(File(baseStorageDir, "checkpoints"))
        val planner = AgentPlanner(modelCaller, toolExecutor)
        val verifier: Part2CompletionVerifier = if (useModelVerifier) {
            ModelOutcomeVerifier(modelCaller)
        } else {
            DefaultCompletionVerifier()
        }
        val supervisor = AgentSupervisor(
            toolExecutor = toolExecutor,
            planner = planner,
            approvalGate = approvalGate,
            maxReplans = maxReplans,
            maxTotalExecutions = maxTotalExecutions,
            checkpointStore = checkpointStore,
            progressListener = progressListener,
            completionVerifier = verifier
        )
        val coordinator = Part2MemoryAgentCoordinator(
            memory = memory,
            planner = planner,
            supervisor = supervisor,
            memoryFileStore = memoryStore,
            checkpointStore = checkpointStore
        )
        coordinator.loadPersistedMemory()
        return Part2RuntimeBundle(
            memory = memory,
            memoryStore = memoryStore,
            checkpointStore = checkpointStore,
            planner = planner,
            supervisor = supervisor,
            coordinator = coordinator
        )
    }
}
