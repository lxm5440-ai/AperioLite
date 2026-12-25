package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.Part2CheckpointStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Agent 监督与自主执行器（第二部分）：
 * - 多轮持续执行 + 失败动态重规划
 * - 长任务状态快照序列化、自动落盘与断点恢复（AgentCheckpoint）
 * - 结构化执行轨迹（AgentTraceEvent）与实时进度回调（AgentProgressListener）
 * - 高风险操作用户授权门控（Part2ApprovalGate）
 * - 多签名震荡防死循环（HashSet 追踪所有已执行/已告警签名）
 * - 可插拔结果核验（Part2CompletionVerifier）与取消信号协作中止
 */
enum class AgentRunStatus {
    COMPLETED,
    PAUSED_FOR_APPROVAL,
    CANCELLED,
    FAILED,
    LOOP_STOPPED
}

data class AgentTraceEvent(
    val stepId: String,
    val toolName: String,
    val eventType: String, // STARTED | SUCCEEDED | FAILED | REPLAN | APPROVAL_DENIED | LOOP_STOPPED | CANCELLED | VERIFIED
    val detail: String,
    val timestampMs: Long = System.currentTimeMillis()
)

data class AgentProgress(
    val taskId: String,
    val completedSteps: Int,
    val totalSteps: Int,
    val currentStepId: String,
    val currentStepTitle: String,
    val eventType: String,
    val message: String,
    val status: AgentRunStatus? = null
)

interface AgentProgressListener {
    fun onProgress(progress: AgentProgress)
}

interface Part2CompletionVerifier {
    fun verify(plan: AgentPlan, outputs: Map<String, String>): Boolean
}

/** 默认核验器：所有步骤输出非空；若步骤声明了 expectedOutcome 且含关键英文/数字标识，检查输出是否为空白或报错占位。 */
class DefaultCompletionVerifier : Part2CompletionVerifier {
    private val failureTokens = listOf("error:", "exception:", "traceback", "failed to")

    override fun verify(plan: AgentPlan, outputs: Map<String, String>): Boolean {
        if (outputs.isEmpty()) return false
        if (outputs.values.any { it.isBlank() }) return false
        val allStepIds = plan.steps.map { it.id }.toSet()
        if (allStepIds.isNotEmpty() && !allStepIds.all { it in outputs.keys }) return false
        if (outputs.values.any { out ->
                val low = out.trim().lowercase()
                failureTokens.any { low.startsWith(it) }
            }
        ) {
            return false
        }
        return true
    }
}

data class AgentCheckpoint(
    val taskId: String,
    val goal: String,
    val plan: AgentPlan,
    val completedStepIds: Set<String>,
    val stepOutputs: Map<String, String>,
    val executedSignatures: Set<String>,
    val replanCount: Int,
    val trace: List<AgentTraceEvent>
) {
    fun toJson(): String {
        val stepsArr = JSONArray()
        plan.steps.forEach { s ->
            stepsArr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("title", s.title)
                    .put("toolName", s.toolName)
                    .put("argsJson", s.argsJson)
                    .put("dependsOn", JSONArray(s.dependsOn))
                    .put("expectedOutcome", s.expectedOutcome)
                    .put("isHighRisk", s.isHighRisk)
            )
        }
        val outputsObj = JSONObject()
        stepOutputs.forEach { (k, v) -> outputsObj.put(k, v) }
        val traceArr = JSONArray()
        trace.forEach { t ->
            traceArr.put(
                JSONObject()
                    .put("stepId", t.stepId)
                    .put("toolName", t.toolName)
                    .put("eventType", t.eventType)
                    .put("detail", t.detail)
                    .put("timestampMs", t.timestampMs)
            )
        }
        return JSONObject()
            .put("taskId", taskId)
            .put("goal", goal)
            .put("planRevision", plan.revision)
            .put("planRationale", plan.rationale)
            .put("steps", stepsArr)
            .put("completedStepIds", JSONArray(completedStepIds.toList()))
            .put("stepOutputs", outputsObj)
            .put("executedSignatures", JSONArray(executedSignatures.toList()))
            .put("replanCount", replanCount)
            .put("trace", traceArr)
            .toString()
    }

    companion object {
        fun fromJson(raw: String): AgentCheckpoint? {
            val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val taskId = o.optString("taskId").trim()
            val goal = o.optString("goal").trim()
            if (taskId.isBlank() || goal.isBlank()) return null

            val stepsArr = o.optJSONArray("steps") ?: JSONArray()
            val steps = (0 until stepsArr.length()).mapNotNull { i ->
                val so = stepsArr.optJSONObject(i) ?: return@mapNotNull null
                val depsArr = so.optJSONArray("dependsOn") ?: JSONArray()
                val deps = (0 until depsArr.length()).mapNotNull { j ->
                    depsArr.optString(j).takeIf { it.isNotBlank() }
                }
                AgentPlanStep(
                    id = so.optString("id"),
                    title = so.optString("title"),
                    toolName = so.optString("toolName"),
                    argsJson = so.optString("argsJson", "{}"),
                    dependsOn = deps,
                    expectedOutcome = so.optString("expectedOutcome"),
                    isHighRisk = so.optBoolean("isHighRisk", false)
                )
            }
            val compArr = o.optJSONArray("completedStepIds") ?: JSONArray()
            val completed = (0 until compArr.length()).mapNotNull {
                compArr.optString(it).takeIf { s -> s.isNotBlank() }
            }.toSet()

            val outputsObj = o.optJSONObject("stepOutputs") ?: JSONObject()
            val outputs = LinkedHashMap<String, String>()
            val keys = outputsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                outputs[k] = outputsObj.optString(k)
            }

            val sigArr = o.optJSONArray("executedSignatures") ?: JSONArray()
            val sigs = (0 until sigArr.length()).mapNotNull {
                sigArr.optString(it).takeIf { s -> s.isNotBlank() }
            }.toSet()

            val traceArr = o.optJSONArray("trace") ?: JSONArray()
            val trace = (0 until traceArr.length()).mapNotNull { i ->
                val to = traceArr.optJSONObject(i) ?: return@mapNotNull null
                AgentTraceEvent(
                    stepId = to.optString("stepId"),
                    toolName = to.optString("toolName"),
                    eventType = to.optString("eventType"),
                    detail = to.optString("detail"),
                    timestampMs = to.optLong("timestampMs", 0L)
                )
            }
            return AgentCheckpoint(
                taskId = taskId,
                goal = goal,
                plan = AgentPlan(
                    taskId = taskId,
                    goal = goal,
                    steps = steps,
                    revision = o.optInt("planRevision", 1),
                    rationale = o.optString("planRationale")
                ),
                completedStepIds = completed,
                stepOutputs = outputs,
                executedSignatures = sigs,
                replanCount = o.optInt("replanCount", 0),
                trace = trace
            )
        }
    }
}

data class AgentRunResult(
    val status: AgentRunStatus,
    val checkpoint: AgentCheckpoint,
    val summary: String,
    val verifiedCompletion: Boolean
)

class AgentSupervisor(
    private val toolExecutor: Part2ToolExecutor,
    private val planner: AgentPlanner,
    private val approvalGate: Part2ApprovalGate,
    private val maxReplans: Int = 2,
    private val maxTotalExecutions: Int = 20,
    private val checkpointStore: Part2CheckpointStore? = null,
    private val progressListener: AgentProgressListener? = null,
    private val completionVerifier: Part2CompletionVerifier = DefaultCompletionVerifier()
) {
    /** 启动新计划执行。 */
    fun execute(
        plan: AgentPlan,
        memoryContext: String = "",
        cancelSignal: Part2CancelSignal? = null
    ): AgentRunResult {
        val cp = AgentCheckpoint(
            taskId = plan.taskId,
            goal = plan.goal,
            plan = plan,
            completedStepIds = emptySet(),
            stepOutputs = emptyMap(),
            executedSignatures = emptySet(),
            replanCount = 0,
            trace = emptyList()
        )
        return resume(cp, memoryContext, cancelSignal)
    }

    /** 从断点恢复继续执行，不会重复运行已完成的步骤。 */
    fun resume(
        checkpoint: AgentCheckpoint,
        memoryContext: String = "",
        cancelSignal: Part2CancelSignal? = null
    ): AgentRunResult {
        var currentPlan = checkpoint.plan
        val completed = LinkedHashSet(checkpoint.completedStepIds)
        val outputs = LinkedHashMap(checkpoint.stepOutputs)
        val seenSignatures = HashSet(checkpoint.executedSignatures)
        val warnedStuckSigs = HashSet<String>()
        val trace = ArrayList(checkpoint.trace)
        var replanCount = checkpoint.replanCount
        var totalRuns = 0

        fun snap(): AgentCheckpoint = AgentCheckpoint(
            taskId = currentPlan.taskId,
            goal = currentPlan.goal,
            plan = currentPlan,
            completedStepIds = completed.toSet(),
            stepOutputs = outputs.toMap(),
            executedSignatures = seenSignatures.toSet(),
            replanCount = replanCount,
            trace = trace.toList()
        )

        fun persist(cp: AgentCheckpoint) {
            checkpointStore?.save(cp)
        }

        fun emit(stepId: String, stepTitle: String, eventType: String, message: String, status: AgentRunStatus? = null) {
            progressListener?.onProgress(
                AgentProgress(
                    taskId = currentPlan.taskId,
                    completedSteps = completed.size,
                    totalSteps = currentPlan.steps.size,
                    currentStepId = stepId,
                    currentStepTitle = stepTitle,
                    eventType = eventType,
                    message = message,
                    status = status
                )
            )
        }

        val pendingQueue = ArrayDeque(currentPlan.steps.filterNot { it.id in completed })

        while (pendingQueue.isNotEmpty()) {
            if (cancelSignal?.isCancelled() == true) {
                trace += AgentTraceEvent("", "", "CANCELLED", "收到用户取消信号，已保存断点")
                val cp = snap()
                persist(cp)
                emit("", "", "CANCELLED", "任务已取消并保留断点", AgentRunStatus.CANCELLED)
                return AgentRunResult(AgentRunStatus.CANCELLED, cp, "任务已取消并保留断点", false)
            }
            if (totalRuns >= maxTotalExecutions) {
                trace += AgentTraceEvent("", "", "LOOP_STOPPED", "达到最大执行步数上限 $maxTotalExecutions")
                val cp = snap()
                persist(cp)
                emit("", "", "LOOP_STOPPED", "达到执行步数上限，已停止", AgentRunStatus.LOOP_STOPPED)
                return AgentRunResult(AgentRunStatus.LOOP_STOPPED, cp, "达到执行步数上限，已停止", false)
            }

            val step = pendingQueue.removeFirst()
            if (step.id in completed) continue

            val sig = signatureOf(step)
            if (sig in warnedStuckSigs) {
                trace += AgentTraceEvent(step.id, step.toolName, "LOOP_STOPPED", "检测到重复/震荡执行：$sig")
                val cp = snap()
                persist(cp)
                emit(step.id, step.title, "LOOP_STOPPED", "检测到循环/震荡操作，已自动停机", AgentRunStatus.LOOP_STOPPED)
                return AgentRunResult(AgentRunStatus.LOOP_STOPPED, cp, "检测到循环/震荡操作，已自动停机", false)
            }

            if (step.isHighRisk) {
                val approved = approvalGate.requestApproval(
                    actionTitle = step.title,
                    riskReason = "该步骤涉及外部修改或不可逆操作",
                    detail = "工具：${step.toolName} · 参数：${step.argsJson.take(200)}"
                )
                if (!approved) {
                    trace += AgentTraceEvent(step.id, step.toolName, "APPROVAL_DENIED", "用户未授权高风险操作")
                    val cp = snap()
                    persist(cp)
                    emit(step.id, step.title, "APPROVAL_DENIED", "等待用户授权后继续", AgentRunStatus.PAUSED_FOR_APPROVAL)
                    return AgentRunResult(AgentRunStatus.PAUSED_FOR_APPROVAL, cp, "等待用户授权后继续", false)
                }
            }

            trace += AgentTraceEvent(step.id, step.toolName, "STARTED", step.title)
            emit(step.id, step.title, "STARTED", "正在执行：${step.title}")
            totalRuns++
            val result = toolExecutor.execute(
                ToolExecutionRequest(
                    toolName = step.toolName,
                    argsJson = step.argsJson,
                    idempotencyKey = "${currentPlan.taskId}:${step.id}:r${currentPlan.revision}",
                    isHighRisk = step.isHighRisk
                )
            )
            seenSignatures += sig

            if (result.success) {
                completed += step.id
                outputs[step.id] = result.output
                trace += AgentTraceEvent(step.id, step.toolName, "SUCCEEDED", result.output.take(200))
                persist(snap())
                emit(step.id, step.title, "SUCCEEDED", "已完成：${step.title}")
            } else {
                warnedStuckSigs += sig
                trace += AgentTraceEvent(step.id, step.toolName, "FAILED", result.output.take(200))
                emit(step.id, step.title, "FAILED", "步骤失败：${step.title}")
                if (replanCount < maxReplans && !step.isHighRisk) {
                    replanCount++
                    val newPlan = planner.replan(
                        currentPlan = currentPlan,
                        completedOutputs = outputs,
                        failedStep = step,
                        failureReason = result.output,
                        memoryContext = memoryContext
                    )
                    trace += AgentTraceEvent(step.id, step.toolName, "REPLAN", "第 $replanCount 次重规划：${newPlan.rationale}")
                    emit(step.id, step.title, "REPLAN", "第 $replanCount 次重规划")
                    if (newPlan.steps.isNotEmpty()) {
                        currentPlan = newPlan
                        pendingQueue.clear()
                        newPlan.steps.filterNot { it.id in completed }.forEach { pendingQueue.addLast(it) }
                        persist(snap())
                        continue
                    }
                }
                val cp = snap()
                persist(cp)
                emit(step.id, step.title, "FAILED", "任务执行失败", AgentRunStatus.FAILED)
                return AgentRunResult(
                    status = AgentRunStatus.FAILED,
                    checkpoint = cp,
                    summary = "步骤「${step.title}」执行失败：${result.output.take(180)}",
                    verifiedCompletion = false
                )
            }
        }

        val verified = completionVerifier.verify(currentPlan, outputs)
        trace += AgentTraceEvent(
            "", "", "VERIFIED",
            if (verified) "所有步骤执行成功并通过结果核验" else "步骤完成但未通过结果核验（输出为空、缺失步骤或包含错误前缀）"
        )
        val finalCp = snap()
        if (verified) {
            checkpointStore?.delete(currentPlan.taskId)
        } else {
            persist(finalCp)
        }
        emit("", "", "VERIFIED", "任务已完成", AgentRunStatus.COMPLETED)
        return AgentRunResult(
            status = AgentRunStatus.COMPLETED,
            checkpoint = finalCp,
            summary = "任务已完成（共 ${completed.size} 步，重规划 $replanCount 次）",
            verifiedCompletion = verified
        )
    }

    private fun signatureOf(step: AgentPlanStep): String =
        step.toolName.trim().lowercase() + "::" + step.argsJson.trim().replace(Regex("\\s+"), "")
}
