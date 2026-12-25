package com.xlm.aperiolite

import com.xlm.aperiolite.core.SelfEvolutionEngine
import com.xlm.aperiolite.core.ToolOrchestrator
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ToolOrchestratorTest {

    @Before fun setUp() {
        SelfEvolutionEngine.reset()
    }

    @Test fun classifiesGithubMutationAndMultiStep() {
        val intent = ToolOrchestrator.classifyIntent("查询 GitHub 仓库然后创建 Issue")
        assertEquals("github", intent.domain)
        assertEquals(ToolOrchestrator.ActionType.EXTERNAL_MUTATION, intent.actionType)
        assertTrue(intent.requiresNetwork)
        assertTrue(intent.isMultiStep)
    }

    @Test fun ranksToolsUsingSelfEvolutionSuccessRateAndCost() {
        repeat(6) {
            SelfEvolutionEngine.observe("gh_good", "github", ok = true, verified = true, latencyMs = 200)
            SelfEvolutionEngine.observe("gh_bad", "github", ok = false, verified = false, latencyMs = 3000)
        }
        val intent = ToolOrchestrator.classifyIntent("列出 github 仓库")
        val ranked = ToolOrchestrator.rankCandidates(
            intent,
            listOf(
                ToolOrchestrator.ToolCandidate("gh_bad", "github", setOf("github", "仓库"), costScore = 0),
                ToolOrchestrator.ToolCandidate("gh_good", "github", setOf("github", "仓库"), costScore = 0),
                ToolOrchestrator.ToolCandidate("gh_paid", "github", setOf("github", "仓库"), costScore = 2)
            ),
            allowPaid = false
        )
        assertEquals(2, ranked.size)
        assertEquals("gh_good", ranked.first().candidate.toolName)
    }

    @Test fun loopGuardBlocksRepeatedCalls() {
        val guard = ToolOrchestrator.LoopGuard(maxSameCall = 2, maxTotalCalls = 10)
        assertTrue(guard.allow("list_repos", "owner/repo").first)
        assertTrue(guard.allow("list_repos", "owner/repo").first)
        assertFalse(guard.allow("list_repos", "owner/repo").first)
    }

    @Test fun executePlanFallsBackAndRecordsLearningFeedback() {
        val intent = ToolOrchestrator.classifyIntent("查询 github issue")
        val plan = ToolOrchestrator.ExecutionPlan(
            intent = intent,
            steps = listOf(
                ToolOrchestrator.PlanStep(
                    id = "s1",
                    toolName = "primary_tool",
                    input = "owner/repo",
                    domain = "github",
                    risk = Risk.SAFE,
                    fallbackTools = listOf("backup_tool"),
                    maxRetries = 0
                )
            )
        )
        val report = ToolOrchestrator.executePlan(plan, isCancelled = { false }) { tool, _ ->
            if (tool == "primary_tool") ToolResult(false, "HTTP 503")
            else ToolResult(true, "#12 Fix bug")
        }
        assertTrue(report.allVerified)
        assertEquals("backup_tool", report.outcomes.single().executedTool)
        assertTrue(report.outcomes.single().usedFallback)
        assertEquals(2, SelfEvolutionEngine.snapshot().size)
    }

    @Test fun executePlanBlocksUnconfirmedSensitiveStep() {
        val intent = ToolOrchestrator.classifyIntent("发送邮件给 test@example.com")
        val plan = ToolOrchestrator.ExecutionPlan(
            intent = intent,
            steps = listOf(
                ToolOrchestrator.PlanStep(
                    id = "s1",
                    toolName = "gmail_send",
                    input = "to=test@example.com",
                    domain = "mail",
                    risk = Risk.CONFIRM,
                    requiresConfirmation = true
                )
            )
        )
        var called = false
        val report = ToolOrchestrator.executePlan(
            plan = plan,
            permissionApprover = { false },
            isCancelled = { false }
        ) { _, _ ->
            called = true
            ToolResult(true, "sent")
        }
        assertFalse(called)
        assertEquals("confirmation_required", report.outcomes.single().blockedReason)
    }
}
