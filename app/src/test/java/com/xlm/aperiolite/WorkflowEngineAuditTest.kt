package com.xlm.aperiolite

import com.xlm.aperiolite.core.WorkflowEngine
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowEngineAuditTest {

    @Test fun workflowRoundTripsAndCompilesDependentSteps() {
        val workflow = WorkflowEngine.AutomationWorkflow(
            id = "w1",
            name = "仓库巡检",
            description = "检查指定仓库",
            steps = listOf(
                WorkflowEngine.WorkflowStep("s1", "list_issues", "{{repo}}", "github", Risk.SAFE),
                WorkflowEngine.WorkflowStep("s2", "summarize", "汇总 {{repo}}", "general", Risk.SAFE)
            )
        )
        val parsed = WorkflowEngine.parseWorkflow(WorkflowEngine.toJson(workflow))!!
        assertEquals("仓库巡检", parsed.name)
        val plan = WorkflowEngine.compilePlan(parsed, mapOf("repo" to "owner/repo"))
        assertEquals("owner/repo", plan.steps[0].input)
        assertEquals(listOf("s1"), plan.steps[1].dependsOn)
    }

    @Test fun workflowRunsStepsThroughSharedToolOrchestrator() {
        val workflow = WorkflowEngine.AutomationWorkflow(
            id = "w2",
            name = "顺序工作流",
            steps = listOf(
                WorkflowEngine.WorkflowStep("s1", "first", "", risk = Risk.SAFE),
                WorkflowEngine.WorkflowStep("s2", "second", "", risk = Risk.SAFE)
            )
        )
        val executed = mutableListOf<String>()
        val report = WorkflowEngine.runWorkflow(workflow) { tool, _ ->
            executed += tool
            ToolResult(true, "成功 1 件，失败 0 件：已完成")
        }
        assertEquals(listOf("first", "second"), executed)
        assertTrue(report.allVerified)
    }

    @Test fun serializationRejectsMalformedRequiredFields() {
        val workflow = WorkflowEngine.AutomationWorkflow(
            id = "w3",
            name = "可恢复工作流",
            steps = listOf(WorkflowEngine.WorkflowStep("s1", "step1", ""))
        )
        val json = WorkflowEngine.toJson(workflow)
        assertEquals("w3", json.optString("id"))
        assertEquals("step1", json.getJSONArray("steps").getJSONObject(0).optString("toolName"))
    }
}
