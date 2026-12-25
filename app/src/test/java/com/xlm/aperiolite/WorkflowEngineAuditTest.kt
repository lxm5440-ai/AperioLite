package com.xlm.aperiolite

import com.xlm.aperiolite.core.WorkflowEngine
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.ToolResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowEngineAuditTest {

    @Test fun detectsSelfLoopAndCircularDependencies() {
        val selfLoop = WorkflowEngine.AutomationWorkflow(
            id = "w1",
            name = "自循环",
            steps = listOf(WorkflowEngine.WorkflowStep("a", "t1", "", dependsOn = listOf("a")))
        )
        assertNotNull(WorkflowEngine.validateWorkflow(selfLoop))

        val cycle = WorkflowEngine.AutomationWorkflow(
            id = "w2",
            name = "互锁循环",
            steps = listOf(
                WorkflowEngine.WorkflowStep("a", "t1", "", dependsOn = listOf("b")),
                WorkflowEngine.WorkflowStep("b", "t2", "", dependsOn = listOf("a"))
            )
        )
        assertNotNull(WorkflowEngine.validateWorkflow(cycle))
        assertNull(WorkflowEngine.topologicalOrder(cycle.steps))
    }

    @Test fun runsInTopologicalOrderWithConditionalBranching() {
        val wf = WorkflowEngine.AutomationWorkflow(
            id = "w3",
            name = "条件工作流",
            steps = listOf(
                WorkflowEngine.WorkflowStep("s2", "tool_ok", "", dependsOn = listOf("s1"), condition = WorkflowEngine.StepCondition.IF_PREV_OK),
                WorkflowEngine.WorkflowStep("s3", "tool_err", "", dependsOn = listOf("s1"), condition = WorkflowEngine.StepCondition.IF_PREV_FAILED),
                WorkflowEngine.WorkflowStep("s1", "tool_first", "")
            )
        )
        val executed = ArrayList<String>()
        val report = WorkflowEngine.runWorkflowWithRecovery(wf, isCancelled = { false }) { tool, _ ->
            executed += tool
            if (tool == "tool_first") ToolResult(false, "network error")
            else ToolResult(true, "recovered")
        }
        assertEquals(listOf("tool_first", "tool_err"), executed)
        assertTrue(report.records.any { it.stepId == "s2" && it.skipped })
    }

    @Test fun resumesSafelyFromCheckpointAfterFailure() {
        val wf = WorkflowEngine.AutomationWorkflow(
            id = "w4",
            name = "可恢复工作流",
            steps = listOf(
                WorkflowEngine.WorkflowStep("s1", "step1", "", maxRetries = 0),
                WorkflowEngine.WorkflowStep("s2", "step2", "", dependsOn = listOf("s1"), maxRetries = 1)
            )
        )
        var s1Calls = 0
        var s2Calls = 0
        val firstRun = WorkflowEngine.runWorkflowWithRecovery(wf, isCancelled = { false }) { tool, _ ->
            if (tool == "step1") { s1Calls++; ToolResult(true, "ok") }
            else { s2Calls++; ToolResult(false, "temp fail") }
        }
        assertEquals("s2", firstRun.failedStepId)
        assertEquals(1, s1Calls)
        assertEquals(2, s2Calls) // 首次 + 1次重试

        val resumed = WorkflowEngine.runWorkflowWithRecovery(
            wf,
            alreadyCompletedIds = firstRun.completedStepIds,
            isCancelled = { false }
        ) { tool, _ ->
            if (tool == "step1") { s1Calls++; ToolResult(true, "ok") }
            else { s2Calls++; ToolResult(true, "done") }
        }
        assertNull(resumed.failedStepId)
        assertEquals(1, s1Calls) // 未重复执行已完成步骤
        assertEquals(3, s2Calls)
    }

    @Test fun rejectsFutureSchemaVersionOnParse() {
        val json = JSONObject().put("schemaVersion", 99).put("id", "x").put("name", "future")
        assertNull(WorkflowEngine.parseWorkflow(json))
        assertFalse(WorkflowEngine.toJson(
            WorkflowEngine.AutomationWorkflow("id1", "ok", steps = listOf(
                WorkflowEngine.WorkflowStep("s1", "t1", "", risk = Risk.SAFE)
            ))
        ).optInt("schemaVersion") == 0)
    }
}
