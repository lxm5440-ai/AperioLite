package com.xlm.aperiolite.core

import android.content.Context
import com.xlm.aperiolite.tools.Ap1State
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.ToolResult
import org.json.JSONArray
import org.json.JSONObject

/**
 * P3 自定义 Agent 与自动化工作流引擎。
 * 复用 ToolOrchestrator 执行多步工作流，继续共享权限确认、防循环、超时与学习反馈。
 */
object WorkflowEngine {

    enum class TriggerType { MANUAL, SCHEDULED, EVENT }

    data class AgentProfile(
        val id: String,
        val name: String,
        val systemPrompt: String,
        val allowedTools: List<String> = emptyList(),
        val preferredModel: String = "",
        val enabled: Boolean = true,
        val updatedAtMs: Long = System.currentTimeMillis()
    )

    data class WorkflowStep(
        val id: String,
        val toolName: String,
        val inputTemplate: String,
        val domain: String = "general",
        val risk: Risk = Risk.SAFE,
        val timeoutMs: Long = 20_000L
    )

    data class AutomationWorkflow(
        val id: String,
        val name: String,
        val description: String = "",
        val trigger: TriggerType = TriggerType.MANUAL,
        val cronOrRule: String = "",
        val steps: List<WorkflowStep>,
        val enabled: Boolean = true,
        val updatedAtMs: Long = System.currentTimeMillis()
    )

    private const val AGENTS_KEY = "ap1_custom_agents"
    private const val WORKFLOWS_KEY = "ap1_automation_workflows"

    fun listAgents(ctx: Context): List<AgentProfile> {
        val arr = Ap1State.jsonArray(ctx, AGENTS_KEY)
        return (0 until arr.length()).mapNotNull { i ->
            parseAgent(arr.optJSONObject(i) ?: return@mapNotNull null)
        }
    }

    fun saveAgent(ctx: Context, agent: AgentProfile): Pair<Boolean, String> {
        val cleanName = agent.name.trim().take(40)
        if (cleanName.isBlank()) return false to "Agent 名称不能为空"
        if (agent.systemPrompt.isBlank()) return false to "Agent 系统指令不能为空"
        val normalized = agent.copy(
            id = agent.id.ifBlank { "agent_" + System.currentTimeMillis() },
            name = cleanName,
            updatedAtMs = System.currentTimeMillis()
        )
        val next = listAgents(ctx).filterNot { it.id == normalized.id } + normalized
        val arr = JSONArray()
        next.forEach { arr.put(toJson(it)) }
        return if (Ap1State.saveJsonArray(ctx, AGENTS_KEY, arr)) {
            true to "已保存 Agent「$cleanName」"
        } else false to "保存 Agent 失败"
    }

    fun deleteAgent(ctx: Context, id: String): Boolean {
        val next = listAgents(ctx).filterNot { it.id == id }
        val arr = JSONArray()
        next.forEach { arr.put(toJson(it)) }
        return Ap1State.saveJsonArray(ctx, AGENTS_KEY, arr)
    }

    fun listWorkflows(ctx: Context): List<AutomationWorkflow> {
        val arr = Ap1State.jsonArray(ctx, WORKFLOWS_KEY)
        return (0 until arr.length()).mapNotNull { i ->
            parseWorkflow(arr.optJSONObject(i) ?: return@mapNotNull null)
        }
    }

    fun saveWorkflow(ctx: Context, wf: AutomationWorkflow): Pair<Boolean, String> {
        val cleanName = wf.name.trim().take(60)
        if (cleanName.isBlank()) return false to "工作流名称不能为空"
        if (wf.steps.isEmpty()) return false to "工作流至少需要一个步骤"
        val normalized = wf.copy(
            id = wf.id.ifBlank { "wf_" + System.currentTimeMillis() },
            name = cleanName,
            updatedAtMs = System.currentTimeMillis()
        )
        val next = listWorkflows(ctx).filterNot { it.id == normalized.id } + normalized
        val arr = JSONArray()
        next.forEach { arr.put(toJson(it)) }
        return if (Ap1State.saveJsonArray(ctx, WORKFLOWS_KEY, arr)) {
            true to "已保存工作流「$cleanName」"
        } else false to "保存工作流失败"
    }

    fun deleteWorkflow(ctx: Context, id: String): Boolean {
        val next = listWorkflows(ctx).filterNot { it.id == id }
        val arr = JSONArray()
        next.forEach { arr.put(toJson(it)) }
        return Ap1State.saveJsonArray(ctx, WORKFLOWS_KEY, arr)
    }

    /** 将模板变量 {{key}} 替换为真实输入并生成 ToolOrchestrator 执行计划。 */
    fun compilePlan(
        wf: AutomationWorkflow,
        variables: Map<String, String> = emptyMap()
    ): ToolOrchestrator.ExecutionPlan {
        val intent = ToolOrchestrator.classifyIntent(wf.name + " " + wf.description)
        val steps = wf.steps.mapIndexed { idx, s ->
            var rendered = s.inputTemplate
            variables.forEach { (k, v) -> rendered = rendered.replace("{{$k}}", v) }
            ToolOrchestrator.PlanStep(
                id = s.id.ifBlank { "step_${idx + 1}" },
                toolName = s.toolName,
                input = rendered,
                domain = s.domain,
                risk = s.risk,
                dependsOn = if (idx > 0) listOf(wf.steps[idx - 1].id.ifBlank { "step_$idx" }) else emptyList(),
                timeoutMs = s.timeoutMs,
                requiresConfirmation = s.risk != Risk.SAFE
            )
        }
        return ToolOrchestrator.ExecutionPlan(intent, steps)
    }

    fun runWorkflow(
        wf: AutomationWorkflow,
        variables: Map<String, String> = emptyMap(),
        permissionApprover: (ToolOrchestrator.PlanStep) -> Boolean = { !it.requiresConfirmation },
        executor: (toolName: String, input: String) -> ToolResult
    ): ToolOrchestrator.PlanReport {
        val plan = compilePlan(wf, variables)
        return ToolOrchestrator.executePlan(
            plan = plan,
            permissionApprover = permissionApprover,
            executor = executor
        )
    }

    fun toJson(a: AgentProfile): JSONObject = JSONObject()
        .put("id", a.id)
        .put("name", a.name)
        .put("systemPrompt", a.systemPrompt)
        .put("allowedTools", JSONArray(a.allowedTools))
        .put("preferredModel", a.preferredModel)
        .put("enabled", a.enabled)
        .put("updatedAtMs", a.updatedAtMs)

    fun parseAgent(o: JSONObject): AgentProfile? {
        val id = o.optString("id").trim()
        val name = o.optString("name").trim()
        if (id.isBlank() || name.isBlank()) return null
        val toolsArr = o.optJSONArray("allowedTools") ?: JSONArray()
        val tools = (0 until toolsArr.length()).mapNotNull {
            toolsArr.optString(it).takeIf { s -> s.isNotBlank() }
        }
        return AgentProfile(
            id = id,
            name = name,
            systemPrompt = o.optString("systemPrompt"),
            allowedTools = tools,
            preferredModel = o.optString("preferredModel"),
            enabled = o.optBoolean("enabled", true),
            updatedAtMs = o.optLong("updatedAtMs", 0L)
        )
    }

    fun toJson(w: AutomationWorkflow): JSONObject {
        val stepsArr = JSONArray()
        w.steps.forEach { s ->
            stepsArr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("toolName", s.toolName)
                    .put("inputTemplate", s.inputTemplate)
                    .put("domain", s.domain)
                    .put("risk", s.risk.name)
                    .put("timeoutMs", s.timeoutMs)
            )
        }
        return JSONObject()
            .put("id", w.id)
            .put("name", w.name)
            .put("description", w.description)
            .put("trigger", w.trigger.name)
            .put("cronOrRule", w.cronOrRule)
            .put("steps", stepsArr)
            .put("enabled", w.enabled)
            .put("updatedAtMs", w.updatedAtMs)
    }

    fun parseWorkflow(o: JSONObject): AutomationWorkflow? {
        val id = o.optString("id").trim()
        val name = o.optString("name").trim()
        if (id.isBlank() || name.isBlank()) return null
        val stepsArr = o.optJSONArray("steps") ?: JSONArray()
        val steps = (0 until stepsArr.length()).mapNotNull { i ->
            val so = stepsArr.optJSONObject(i) ?: return@mapNotNull null
            val toolName = so.optString("toolName").trim()
            if (toolName.isBlank()) return@mapNotNull null
            val risk = runCatching { Risk.valueOf(so.optString("risk", "SAFE")) }
                .getOrDefault(Risk.SAFE)
            WorkflowStep(
                id = so.optString("id").ifBlank { "step_${i + 1}" },
                toolName = toolName,
                inputTemplate = so.optString("inputTemplate"),
                domain = so.optString("domain", "general"),
                risk = risk,
                timeoutMs = so.optLong("timeoutMs", 20_000L)
            )
        }
        val trigger = runCatching { TriggerType.valueOf(o.optString("trigger", "MANUAL")) }
            .getOrDefault(TriggerType.MANUAL)
        return AutomationWorkflow(
            id = id,
            name = name,
            description = o.optString("description"),
            trigger = trigger,
            cronOrRule = o.optString("cronOrRule"),
            steps = steps,
            enabled = o.optBoolean("enabled", true),
            updatedAtMs = o.optLong("updatedAtMs", 0L)
        )
    }
}
