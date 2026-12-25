package com.xlm.aperiolite.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Agent 规划系统（第二部分）：
 * - 复杂目标拆解为带依赖关系的有序步骤计划（DAG）
 * - Kahn 拓扑排序与循环依赖检测
 * - 结合用户历史偏好与任务经验注入提示词
 * - 基于执行失败/阻塞结果动态重规划（replan）
 */
data class AgentPlanStep(
    val id: String,
    val title: String,
    val toolName: String,
    val argsJson: String = "{}",
    val dependsOn: List<String> = emptyList(),
    val expectedOutcome: String = "",
    val isHighRisk: Boolean = false
)

data class AgentPlan(
    val taskId: String = UUID.randomUUID().toString(),
    val goal: String,
    val steps: List<AgentPlanStep>,
    val revision: Int = 1,
    val rationale: String = ""
)

class AgentPlanner(
    private val modelCaller: Part2ModelCaller,
    private val toolExecutor: Part2ToolExecutor
) {
    /**
     * 为目标生成可执行计划：
     * 1. 优先通过第一部分统一模型接口输出严格 JSON 计划；
     * 2. 若模型不可用或返回非法 JSON / 循环依赖，回退到确定性拆解策略。
     */
    fun createPlan(
        goal: String,
        memoryContext: String = "",
        maxSteps: Int = 8
    ): AgentPlan {
        val cleanGoal = goal.trim()
        val available = toolExecutor.listAvailableTools()
        val sysPrompt = buildString {
            append("你是任务规划器，请把用户目标拆解为严格 JSON 计划，不得输出多余说明。\n")
            append("JSON 格式：{\"rationale\":\"...\",\"steps\":[{\"id\":\"s1\",\"title\":\"...\",\"toolName\":\"...\",\"argsJson\":\"{}\",\"dependsOn\":[],\"expectedOutcome\":\"...\",\"isHighRisk\":false}]}\n")
            append("可用工具：").append(available.joinToString(", "))
            if (memoryContext.isNotBlank()) {
                append("\n").append(memoryContext)
            }
        }
        val modelRes = modelCaller.complete(sysPrompt, cleanGoal, requireJson = true)
        val parsed = modelRes.getOrNull()?.let { parsePlanJson(cleanGoal, it, revision = 1, maxSteps = maxSteps) }
        if (parsed != null && topologicalOrder(parsed.steps) != null) {
            return parsed.copy(steps = topologicalOrder(parsed.steps)!!)
        }
        return fallbackPlan(cleanGoal, available, maxSteps)
    }

    /** 根据当前已完成步骤与失败信息动态重规划剩余步骤。 */
    fun replan(
        currentPlan: AgentPlan,
        completedOutputs: Map<String, String>,
        failedStep: AgentPlanStep,
        failureReason: String,
        memoryContext: String = "",
        maxSteps: Int = 8
    ): AgentPlan {
        val available = toolExecutor.listAvailableTools()
        val sysPrompt = buildString {
            append("你是任务重规划器。请跳过已完成步骤，针对失败原因给出替代步骤 JSON。\n")
            append("JSON 格式：{\"rationale\":\"...\",\"steps\":[{\"id\":\"...\",\"title\":\"...\",\"toolName\":\"...\",\"argsJson\":\"{}\",\"dependsOn\":[],\"expectedOutcome\":\"...\",\"isHighRisk\":false}]}\n")
            append("可用工具：").append(available.joinToString(", "))
            if (memoryContext.isNotBlank()) append("\n").append(memoryContext)
        }
        val userPrompt = buildString {
            append("原目标：").append(currentPlan.goal).append("\n")
            append("已完成步骤：").append(completedOutputs.keys.joinToString(", ")).append("\n")
            append("失败步骤：").append(failedStep.id).append("（").append(failedStep.toolName).append("）\n")
            append("失败原因：").append(failureReason.take(300))
        }
        val modelRes = modelCaller.complete(sysPrompt, userPrompt, requireJson = true)
        val nextRev = currentPlan.revision + 1
        val parsed = modelRes.getOrNull()?.let {
            parsePlanJson(currentPlan.goal, it, revision = nextRev, maxSteps = maxSteps)
        }
        if (parsed != null && parsed.steps.isNotEmpty() && topologicalOrder(parsed.steps) != null) {
            return parsed.copy(taskId = currentPlan.taskId, steps = topologicalOrder(parsed.steps)!!)
        }
        // 模型重规划不可用时的安全降级：换用除失败工具外的首个可用工具重试一次
        val altTool = available.firstOrNull { it != failedStep.toolName }
        val remaining = if (altTool != null) {
            listOf(
                failedStep.copy(
                    id = "${failedStep.id}_alt_r$nextRev",
                    title = "${failedStep.title}（替代方案）",
                    toolName = altTool,
                    dependsOn = emptyList()
                )
            )
        } else emptyList()
        return currentPlan.copy(
            revision = nextRev,
            steps = remaining,
            rationale = "模型重规划不可用，已切换备选工具"
        )
    }

    /** Kahn 拓扑排序：检测到循环依赖或未知依赖时返回 null。 */
    fun topologicalOrder(steps: List<AgentPlanStep>): List<AgentPlanStep>? {
        val byId = steps.associateBy { it.id }
        if (byId.size != steps.size) return null
        val inDegree = LinkedHashMap<String, Int>()
        val adj = HashMap<String, MutableList<String>>()
        for (s in steps) {
            inDegree[s.id] = 0
            adj[s.id] = ArrayList()
        }
        for (s in steps) {
            for (dep in s.dependsOn.distinct()) {
                if (dep == s.id || dep !in byId) return null
                adj[dep]!!.add(s.id)
                inDegree[s.id] = (inDegree[s.id] ?: 0) + 1
            }
        }
        val queue = ArrayDeque<String>()
        inDegree.forEach { (id, deg) -> if (deg == 0) queue.addLast(id) }
        val out = ArrayList<AgentPlanStep>()
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            out += byId[cur]!!
            for (nxt in adj[cur].orEmpty()) {
                val nd = (inDegree[nxt] ?: 0) - 1
                inDegree[nxt] = nd
                if (nd == 0) queue.addLast(nxt)
            }
        }
        return if (out.size == steps.size) out else null
    }

    fun parsePlanJson(goal: String, raw: String, revision: Int, maxSteps: Int): AgentPlan? {
        val jsonText = extractJsonObject(raw) ?: return null
        val obj = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val arr = obj.optJSONArray("steps") ?: return null
        val steps = (0 until arr.length()).mapNotNull { i ->
            val so = arr.optJSONObject(i) ?: return@mapNotNull null
            val toolName = so.optString("toolName").trim()
            if (toolName.isBlank()) return@mapNotNull null
            val depsArr = so.optJSONArray("dependsOn") ?: JSONArray()
            val deps = (0 until depsArr.length()).mapNotNull { j ->
                depsArr.optString(j).takeIf { it.isNotBlank() }
            }
            val argsRaw = so.opt("argsJson")
            val argsJson = when (argsRaw) {
                is JSONObject -> argsRaw.toString()
                is String -> argsRaw.ifBlank { "{}" }
                else -> "{}"
            }
            AgentPlanStep(
                id = so.optString("id").trim().ifBlank { "s${i + 1}" },
                title = so.optString("title").trim().ifBlank { toolName },
                toolName = toolName,
                argsJson = argsJson,
                dependsOn = deps,
                expectedOutcome = so.optString("expectedOutcome").trim(),
                isHighRisk = so.optBoolean("isHighRisk", false)
            )
        }.take(maxSteps.coerceIn(1, 20))
        if (steps.isEmpty()) return null
        return AgentPlan(
            goal = goal,
            steps = steps,
            revision = revision,
            rationale = obj.optString("rationale").trim()
        )
    }

    private fun fallbackPlan(goal: String, availableTools: List<String>, maxSteps: Int): AgentPlan {
        val parts = goal.split(Regex("(?:然后|接着|并且|；|\\n)+"))
            .map { it.trim() }
            .filter { it.length >= 2 }
            .take(maxSteps.coerceIn(1, 8))
            .ifEmpty { listOf(goal) }
        val defaultTool = availableTools.firstOrNull() ?: "general_execute"
        val steps = parts.mapIndexed { idx, part ->
            AgentPlanStep(
                id = "s${idx + 1}",
                title = part.take(60),
                toolName = defaultTool,
                argsJson = JSONObject().put("input", part).toString(),
                dependsOn = if (idx > 0) listOf("s$idx") else emptyList(),
                expectedOutcome = "完成：$part",
                isHighRisk = listOf("删除", "发送", "提交", "创建", "delete", "send", "create")
                    .any { it in part.lowercase() }
            )
        }
        return AgentPlan(
            goal = goal,
            steps = steps,
            revision = 1,
            rationale = "使用确定性目标拆解回退计划"
        )
    }

    private fun extractJsonObject(raw: String): String? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return raw.substring(start, end + 1)
    }
}
