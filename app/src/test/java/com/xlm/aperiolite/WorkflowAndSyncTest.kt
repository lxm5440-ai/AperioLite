package com.xlm.aperiolite

import com.xlm.aperiolite.core.WorkflowEngine
import com.xlm.aperiolite.sync.SyncEnvelope
import com.xlm.aperiolite.tools.Risk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowAndSyncTest {

    @Test fun workflowRoundTripsJsonAndRendersTemplateVariables() {
        val wf = WorkflowEngine.AutomationWorkflow(
            id = "wf1",
            name = "每日仓库巡检",
            description = "检查未关闭 Issue",
            trigger = WorkflowEngine.TriggerType.SCHEDULED,
            steps = listOf(
                WorkflowEngine.WorkflowStep("s1", "github_issues", "{{repo}}", "github", Risk.SAFE)
            )
        )
        val parsed = WorkflowEngine.parseWorkflow(WorkflowEngine.toJson(wf))!!
        assertEquals("每日仓库巡检", parsed.name)
        val plan = WorkflowEngine.compilePlan(parsed, mapOf("repo" to "lxm5440-ai/AperioLite"))
        assertEquals("lxm5440-ai/AperioLite", plan.steps.single().input)
    }

    @Test fun syncEnvelopeStripsSecretsAndResolvesLwwConflicts() {
        val local = listOf(
            SyncEnvelope.SyncItem("github_token", "enc:xxx", updatedAtMs = 9999L, deviceId = "A"),
            SyncEnvelope.SyncItem("theme", "mint", updatedAtMs = 100L, deviceId = "A"),
            SyncEnvelope.SyncItem("note_1", "old", updatedAtMs = 100L, deviceId = "A")
        )
        val remote = listOf(
            SyncEnvelope.SyncItem("openai_api_key", "sk-secret", updatedAtMs = 9999L, deviceId = "B"),
            SyncEnvelope.SyncItem("theme", "cream", updatedAtMs = 200L, deviceId = "B"),
            SyncEnvelope.SyncItem("note_1", "new", updatedAtMs = 50L, deviceId = "B")
        )
        val res = SyncEnvelope.merge(local, remote)
        assertEquals(2, res.strippedSecrets)
        assertFalse(res.merged.containsKey("github_token"))
        assertFalse(res.merged.containsKey("openai_api_key"))
        assertEquals("cream", res.merged["theme"]?.payload)
        assertEquals("old", res.merged["note_1"]?.payload)
        assertTrue(res.conflictsResolved == 2)
    }
}
