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

    @Test fun splits再AndAsciiSemicolonConsistently() {
        val intent = ToolOrchestrator.classifyIntent(
            "查询 GitHub 仓库，再读取邮件")
        assertTrue(intent.isMultiStep)
        val ranked = ToolOrchestrator.rankCandidates(intent, listOf(
            ToolOrchestrator.ToolCandidate("github_read", "github", setOf("仓库")),
            ToolOrchestrator.ToolCandidate("mail_read", "mail", setOf("邮件"))
        ))
        val plan = ToolOrchestrator.buildPlan(intent, ranked)
        assertEquals(2, plan.steps.size)
        assertEquals("github_read", plan.steps[0].toolName)
        assertEquals("mail_read", plan.steps[1].toolName)
        val ascii = ToolOrchestrator.classifyIntent(
            "查询 GitHub 仓库;读取邮件")
        assertTrue(ascii.isMultiStep)
        assertEquals(2, ToolOrchestrator.buildPlan(ascii, ranked).steps.size)
    }

    @Test fun confirmRiskCannotBeDisabledByPlanFlag() {
        val intent = ToolOrchestrator.classifyIntent("执行需确认的操作")
        val plan = ToolOrchestrator.ExecutionPlan(intent, listOf(
            ToolOrchestrator.PlanStep(
                "confirm", "external_write", "write", "general",
                Risk.CONFIRM, requiresConfirmation = false
            )
        ))
        var executed = false
        val report = ToolOrchestrator.executePlan(
            plan, isCancelled = { false }
        ) { _, _ ->
            executed = true
            ToolResult(true, "已执行")
        }
        assertFalse(executed)
        assertEquals("confirmation_required",
            report.outcomes.single().blockedReason)
    }

    @Test fun unknownExecutionStateDoesNotRunFallback() {
        val intent = ToolOrchestrator.classifyIntent("创建 issue")
        val plan = ToolOrchestrator.ExecutionPlan(intent, listOf(
            ToolOrchestrator.PlanStep(
                id = "step_1", toolName = "primary_create", input = "创建 issue",
                domain = "github", risk = Risk.SAFE,
                fallbackTools = listOf("backup_create"),
                requiresConfirmation = false
            )
        ))
        var fallbackExecuted = false
        var primaryCalls = 0
        val report = ToolOrchestrator.executePlan(
            plan,
            isCancelled = { false }
        ) { tool, _ ->
            if (tool == "primary_create") {
                primaryCalls++
                ToolResult(false, "工具执行超时，执行状态可能未知")
            } else {
                fallbackExecuted = true
                ToolResult(true, "已创建")
            }
        }
        assertEquals(1, primaryCalls)
        assertFalse(fallbackExecuted)
        assertEquals(ToolOrchestrator.VerifyStatus.UNVERIFIED,
            report.outcomes.single().verifyStatus)
    }

    @Test fun fallbackToolCannotLowerRiskOrSkipItsOwnApproval() {
        val intent = ToolOrchestrator.classifyIntent("查询仓库")
        val plan = ToolOrchestrator.ExecutionPlan(intent, listOf(
            ToolOrchestrator.PlanStep(
                id = "step_1", toolName = "primary_read", input = "查询仓库",
                domain = "github", risk = Risk.SAFE,
                fallbackTools = listOf("sensitive_fallback"),
                fallbackRiskByTool = mapOf("sensitive_fallback" to Risk.CONFIRM),
                requiresConfirmation = false
            )
        ))
        var sensitiveExecuted = false
        val report = ToolOrchestrator.executePlan(
            plan,
            permissionApprover = { it.toolName != "sensitive_fallback" },
            isCancelled = { false }
        ) { tool, _ ->
            if (tool == "primary_read") ToolResult(false, "HTTP 503")
            else {
                sensitiveExecuted = true
                ToolResult(true, "完成")
            }
        }
        assertFalse(sensitiveExecuted)
        assertEquals("primary_read",
            report.outcomes.single().executedTool)
        assertEquals(ToolOrchestrator.VerifyStatus.FAILURE,
            report.outcomes.single().verifyStatus)
    }

    @Test fun longPartialSuccessCannotBeMarkedVerified() {
        val result = ToolResult(
            true,
            "成功处理 120 项，其中 2 项失败。" + "详细结果。".repeat(40)
        )
        assertEquals(ToolOrchestrator.VerifyStatus.UNVERIFIED,
            ToolOrchestrator.verifyResult(result))
    }

    @Test fun zeroFailureSummaryCanStillBeVerified() {
        assertEquals(ToolOrchestrator.VerifyStatus.VERIFIED_SUCCESS,
            ToolOrchestrator.verifyResult(
                ToolResult(true, "成功 12 件，失败 0 件：已完成")
            ))
    }

    @Test fun interruptedRetryBackoffPreservesCancellationSignal() {
        val intent = ToolOrchestrator.classifyIntent("查询 github issue")
        val plan = ToolOrchestrator.ExecutionPlan(intent, listOf(
            ToolOrchestrator.PlanStep(
                id = "s1", toolName = "read_issue", input = "owner/repo#1",
                domain = "github", risk = Risk.SAFE, maxRetries = 1,
                fallbackTools = listOf("fallback_read")
            )
        ))
        val caller = Thread.currentThread()
        var calls = 0
        val report = ToolOrchestrator.executePlan(
            plan,
            isCancelled = { false }
        ) { _, _ ->
            calls++
            // Interrupt the orchestrating thread while the worker returns a retryable failure.
            caller.interrupt()
            ToolResult(false, "上游服务失败")
        }
        assertTrue(report.aborted)
        assertEquals(1, calls)
        assertTrue(Thread.currentThread().isInterrupted)
        Thread.interrupted() // restore test thread state for following tests
    }

    @Test fun loopGuardAllowsUnboundedDistinctCallsButBlocksExactDuplicates() {
        val guard = ToolOrchestrator.LoopGuard()
        repeat(32) { index ->
            assertTrue("distinct call $index should remain available",
                guard.allow("tool_$index", "parameter_$index").first)
        }
        val sharedPrefix = "x".repeat(200)
        assertTrue(guard.allow("same_tool", sharedPrefix + "a").first)
        assertTrue(guard.allow("same_tool", sharedPrefix + "b").first)
        assertTrue(guard.allow("list_repos", "owner/repo").first)
        assertFalse(guard.allow("list_repos", "owner/repo").first)
    }

    @Test fun buildPlanDoesNotTruncateLongMultiStepRequestsOrFallbackChoices() {
        val request = (1..10).joinToString("；") { "查询 GitHub 仓库 $it" }
        val intent = ToolOrchestrator.classifyIntent(request)
        val ranked = ToolOrchestrator.rankCandidates(intent, listOf(
            ToolOrchestrator.ToolCandidate("gh_primary", "github", setOf("github", "仓库")),
            ToolOrchestrator.ToolCandidate("gh_fallback_1", "github", setOf("github", "仓库")),
            ToolOrchestrator.ToolCandidate("gh_fallback_2", "github", setOf("github", "仓库")),
            ToolOrchestrator.ToolCandidate("gh_fallback_3", "github", setOf("github", "仓库"))
        ))
        val plan = ToolOrchestrator.buildPlan(intent, ranked)
        assertEquals(10, plan.steps.size)
        val readIntent = ToolOrchestrator.classifyIntent("查询 GitHub 仓库")
        val readPlan = ToolOrchestrator.buildPlan(readIntent, ranked)
        assertEquals(3, readPlan.steps.single().fallbackTools.size)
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
        assertEquals(ToolOrchestrator.VerifyStatus.VERIFIED_SUCCESS,
            report.outcomes.single().verifyStatus)
        assertEquals(2, SelfEvolutionEngine.snapshot().size)
    }


    @Test fun buildPlanAddsFallbackToolsForReadOnlyTasks() {
        val intent = ToolOrchestrator.classifyIntent("查询 GitHub 仓库")
        val ranked = ToolOrchestrator.rankCandidates(intent, listOf(
            ToolOrchestrator.ToolCandidate("primary", "github", setOf("仓库")),
            ToolOrchestrator.ToolCandidate("secondary", "github", setOf("仓库"))
        ))
        val step = ToolOrchestrator.buildPlan(intent, ranked).steps.single()
        assertEquals("primary", step.toolName)
        assertEquals(listOf("secondary"), step.fallbackTools)
        assertEquals(Risk.SAFE, step.fallbackRiskByTool["secondary"])
    }

    @Test fun buildPlanRunsSimultaneousActionsInParallelAndKeepsSequentialDependencies() {
        val parallelIntent = ToolOrchestrator.classifyIntent("查询 GitHub 仓库同时读取邮件")
        val ranked = ToolOrchestrator.rankCandidates(parallelIntent, listOf(
            ToolOrchestrator.ToolCandidate("github_read", "github", setOf("仓库")),
            ToolOrchestrator.ToolCandidate("mail_read", "mail", setOf("邮件"))
        ))
        val parallel = ToolOrchestrator.buildPlan(parallelIntent, ranked)
        assertEquals(2, parallel.steps.size)
        assertTrue(parallel.steps.all { it.dependsOn.isEmpty() })

        val sequential = ToolOrchestrator.buildPlan(
            ToolOrchestrator.classifyIntent("查询 GitHub 仓库然后读取邮件"), ranked)
        assertEquals(listOf("step_1"), sequential.steps[1].dependsOn)

        val grouped = ToolOrchestrator.buildPlan(
            ToolOrchestrator.classifyIntent(
                "先查仓库然后同时读邮件并且查 issue 再总结"), ranked)
        assertEquals(listOf("step_1"), grouped.steps[1].dependsOn)
        assertEquals(listOf("step_1"), grouped.steps[2].dependsOn)
        assertEquals(listOf("step_2", "step_3"), grouped.steps[3].dependsOn)
    }

    @Test fun failedDependencySkipsDependentStep() {
        val intent = ToolOrchestrator.classifyIntent("查询 GitHub 然后读取邮件")
        val plan = ToolOrchestrator.ExecutionPlan(intent, listOf(
            ToolOrchestrator.PlanStep("s1", "first", "q", "github", Risk.SAFE,
                maxRetries = 0),
            ToolOrchestrator.PlanStep("s2", "second", "read", "mail", Risk.SAFE,
                dependsOn = listOf("s1"))
        ))
        val called = mutableListOf<String>()
        val report = ToolOrchestrator.executePlan(plan, isCancelled = { false }) { tool, _ ->
            called += tool
            ToolResult(false, "上游服务失败")
        }
        assertEquals(listOf("first"), called)
        assertEquals("dependency_failed", report.outcomes.last().blockedReason)
        assertFalse(report.allVerified)
    }

    @Test fun blockedRiskCannotBeOverriddenByApprovalCallback() {
        val intent = ToolOrchestrator.classifyIntent("执行危险操作")
        val plan = ToolOrchestrator.ExecutionPlan(intent, listOf(
            ToolOrchestrator.PlanStep("blocked", "danger", "run", "general", Risk.BLOCK,
                requiresConfirmation = false)
        ))
        var called = false
        val report = ToolOrchestrator.executePlan(
            plan, permissionApprover = { true }, isCancelled = { false }
        ) { _, _ -> called = true; ToolResult(true, "不应执行") }
        assertFalse(called)
        assertEquals("risk_blocked", report.outcomes.single().blockedReason)
    }

    @Test fun blockedRiskIsNeverRankedAsCandidate() {
        val intent = ToolOrchestrator.classifyIntent("运行命令")
        val ranked = ToolOrchestrator.rankCandidates(intent, listOf(
            ToolOrchestrator.ToolCandidate("blocked", "general", emptySet(), risk = Risk.BLOCK),
            ToolOrchestrator.ToolCandidate("safe", "general", emptySet(), risk = Risk.SAFE)
        ))
        assertEquals(listOf("safe"), ranked.map { it.candidate.toolName })
    }

    @Test fun timeoutRequestsWorkerInterruptionAndReportsUnknownStateHonestly() {
        val interrupted = java.util.concurrent.CountDownLatch(1)
        val intent = ToolOrchestrator.classifyIntent("读取文件")
        val plan = ToolOrchestrator.ExecutionPlan(intent, listOf(
            ToolOrchestrator.PlanStep("slow", "slow_tool", "read", "document",
                Risk.SAFE, timeoutMs = 500L, maxRetries = 0)
        ))
        val report = ToolOrchestrator.executePlan(plan, isCancelled = { false }) { _, _ ->
            try {
                Thread.sleep(5_000L)
                ToolResult(true, "不应在超时后返回")
            } catch (e: InterruptedException) {
                interrupted.countDown()
                throw e
            }
        }
        assertTrue(interrupted.await(1, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(report.outcomes.single().output.contains("状态可能未知"))
        assertFalse(report.allVerified)
    }

    @Test fun invalidPlanIsRejectedBeforeAnyToolRuns() {
        val intent = ToolOrchestrator.classifyIntent("读取文件然后读取邮件")
        val plans = listOf(
            ToolOrchestrator.ExecutionPlan(intent, listOf(
                ToolOrchestrator.PlanStep("dup", "first", "a", "general", Risk.SAFE),
                ToolOrchestrator.PlanStep("dup", "second", "b", "general", Risk.SAFE)
            )),
            ToolOrchestrator.ExecutionPlan(intent, listOf(
                ToolOrchestrator.PlanStep("one", "first", "a", "general", Risk.SAFE,
                    dependsOn = listOf("missing"))
            )),
            ToolOrchestrator.ExecutionPlan(intent, listOf(
                ToolOrchestrator.PlanStep("one", "first", "a", "general", Risk.SAFE,
                    dependsOn = listOf("two")),
                ToolOrchestrator.PlanStep("two", "second", "b", "general", Risk.SAFE)
            ))
        )
        plans.forEach { plan ->
            var called = false
            val report = ToolOrchestrator.executePlan(plan, isCancelled = { false }) { _, _ ->
                called = true
                ToolResult(true, "不应执行")
            }
            assertFalse(called)
            assertTrue(report.aborted)
            assertFalse(report.allVerified)
            assertTrue(report.outcomes.all { it.blockedReason == "invalid_plan" })
        }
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

    @Test fun mixedPlanKeepsReadFallbackButNeverRetriesWriteStep() {
        val intent = ToolOrchestrator.classifyIntent(
            "查询 GitHub 仓库然后创建 Issue")
        val plan = ToolOrchestrator.ExecutionPlan(intent, listOf(
            ToolOrchestrator.PlanStep(
                id = "read", toolName = "primary_read", input = "查询 GitHub 仓库",
                domain = "github", risk = Risk.SAFE,
                fallbackTools = listOf("backup_read"), maxRetries = 0
            ),
            ToolOrchestrator.PlanStep(
                id = "write", toolName = "create_issue", input = "创建 Issue",
                domain = "github", risk = Risk.SAFE,
                maxRetries = 2, requiresConfirmation = false
            )
        ))
        val calls = mutableListOf<String>()
        val report = ToolOrchestrator.executePlan(
            plan, permissionApprover = { true }, isCancelled = { false }
        ) { tool, _ ->
            calls += tool
            when (tool) {
                "primary_read" -> ToolResult(false, "HTTP 503")
                "backup_read" -> ToolResult(true, "仓库列表已读取")
                else -> ToolResult(false, "HTTP 503")
            }
        }
        assertEquals(listOf("primary_read", "backup_read", "create_issue"), calls)
        assertEquals("backup_read", report.outcomes[0].executedTool)
        assertEquals(1, report.outcomes[1].attempts)
        assertFalse(report.allVerified)
    }


    @Test fun malformedToolDefinitionsAreRejectedBeforeExecution() {
        val intent = ToolOrchestrator.classifyIntent("查询 GitHub 仓库")
        val invalidSteps = listOf(
            ToolOrchestrator.PlanStep("blank_tool", "  ", "query", "github", Risk.SAFE),
            ToolOrchestrator.PlanStep("blank_fallback", "read", "query", "github", Risk.SAFE,
                fallbackTools = listOf(" ")),
            ToolOrchestrator.PlanStep("orphan_risk", "read", "query", "github", Risk.SAFE,
                fallbackTools = listOf("backup"),
                fallbackRiskByTool = mapOf("other_tool" to Risk.CONFIRM)),
            ToolOrchestrator.PlanStep("zero_timeout", "read", "query", "github", Risk.SAFE,
                timeoutMs = 0L),
            ToolOrchestrator.PlanStep("duplicate_fallback", "read", "query", "github", Risk.SAFE,
                fallbackTools = listOf("backup", "backup")),
            ToolOrchestrator.PlanStep("primary_as_fallback", "read", "query", "github", Risk.SAFE,
                fallbackTools = listOf("read")),
            ToolOrchestrator.PlanStep("padded_tool", " read ", "query", "github", Risk.SAFE)
        )
        invalidSteps.forEach { step ->
            var called = false
            val report = ToolOrchestrator.executePlan(
                ToolOrchestrator.ExecutionPlan(intent, listOf(step)),
                isCancelled = { false }
            ) { _, _ ->
                called = true
                ToolResult(true, "不应执行")
            }
            assertFalse("malformed step must never reach executor: ${step.id}", called)
            assertTrue(report.aborted)
            assertFalse(report.allVerified)
            assertEquals("invalid_plan", report.outcomes.single().blockedReason)
        }
    }

    @Test fun safeMarkedMutationsNeverEnterParallelReadBatches() {
        val reads = listOf(
            ToolOrchestrator.PlanStep("read_a", "read_a", "读取文件列表", "document", Risk.SAFE),
            ToolOrchestrator.PlanStep("read_b", "read_b", "查询 GitHub 仓库", "github", Risk.SAFE)
        )
        val mutation = ToolOrchestrator.PlanStep(
            "write", "create_issue", "创建 Issue", "github", Risk.SAFE,
            requiresConfirmation = false
        )
        assertTrue(ToolOrchestrator.isParallelSafeReadStep(reads[0]))
        assertTrue(ToolOrchestrator.isParallelSafeReadStep(reads[1]))
        assertFalse(ToolOrchestrator.isParallelSafeReadStep(mutation))
        val batches = ToolOrchestrator.groupParallelBatches(reads + mutation)
        assertTrue(batches.any { it.size == 2 && it.map { step -> step.id }.toSet() ==
            setOf("read_a", "read_b") })
        assertTrue(batches.any { it.size == 1 && it.single().id == "write" })
    }


    @Test fun parallelExecutorSkipsSingletonWhenItsDependencyFailedBeforeCallingTool() {
        val intent = ToolOrchestrator.classifyIntent(
            "读取文件同时查询仓库然后读取邮件")
        val plan = ToolOrchestrator.ExecutionPlan(intent, listOf(
            ToolOrchestrator.PlanStep(
                "first", "first_read", "读取文件", "document", Risk.SAFE),
            ToolOrchestrator.PlanStep(
                "parallel", "parallel_read", "查询仓库", "github", Risk.SAFE),
            ToolOrchestrator.PlanStep(
                "dependent", "dependent_read", "读取邮件", "mail", Risk.SAFE,
                dependsOn = listOf("first"))
        ))
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val report = ToolOrchestrator.executePlanParallel(
            plan, isCancelled = { false }
        ) { tool, _ ->
            calls += tool
            if (tool == "first_read") ToolResult(false, "读取失败")
            else ToolResult(true, "读取成功")
        }
        assertTrue(calls.contains("first_read"))
        assertTrue(calls.contains("parallel_read"))
        assertFalse("dependent tool must never run after failed prerequisite",
            calls.contains("dependent_read"))
        assertEquals("dependency_failed",
            report.outcomes.first { it.stepId == "dependent" }.blockedReason)
    }

}
