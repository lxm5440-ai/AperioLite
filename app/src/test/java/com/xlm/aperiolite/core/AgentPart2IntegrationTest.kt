package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.LongTermMemorySystem
import com.xlm.aperiolite.data.MemoryCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPart2IntegrationTest {

    private class FakeModel(private val handler: (String, String) -> Result<String>) : Part2ModelCaller {
        var lastSystemPrompt: String = ""
        override fun complete(systemPrompt: String, userPrompt: String, requireJson: Boolean): Result<String> {
            lastSystemPrompt = systemPrompt
            return handler(systemPrompt, userPrompt)
        }
    }

    private class FakeTools(
        private val tools: List<String>,
        private val handler: (ToolExecutionRequest) -> ToolExecutionResult
    ) : Part2ToolExecutor {
        val executedRequests = ArrayList<ToolExecutionRequest>()
        override fun listAvailableTools(): List<String> = tools
        override fun execute(request: ToolExecutionRequest): ToolExecutionResult {
            executedRequests += request
            return handler(request)
        }
    }

    @Test
    fun plannerParsesJsonSortsDependenciesAndRejectsCycles() {
        val tools = FakeTools(listOf("search_docs", "summarize")) {
            ToolExecutionResult(true, "ok")
        }
        val model = FakeModel { _, _ ->
            Result.success(
                """
                ```json
                {
                  "rationale": "先检索再总结",
                  "steps": [
                    {"id":"s2","title":"总结","toolName":"summarize","dependsOn":["s1"],"argsJson":"{\"mode\":\"brief\"}"},
                    {"id":"s1","title":"检索","toolName":"search_docs","dependsOn":[]}
                  ]
                }
                ```
                """.trimIndent()
            )
        }
        val planner = AgentPlanner(model, tools)
        val plan = planner.createPlan("整理项目架构")
        assertEquals(listOf("s1", "s2"), plan.steps.map { it.id })

        // 循环依赖必须返回 null
        val cyclic = listOf(
            AgentPlanStep("a", "A", "search_docs", dependsOn = listOf("b")),
            AgentPlanStep("b", "B", "summarize", dependsOn = listOf("a"))
        )
        assertEquals(null, planner.topologicalOrder(cyclic))

        // 模型返回循环依赖时自动回退到确定性拆解计划
        val cyclicModel = FakeModel { _, _ ->
            Result.success("""{"steps":[{"id":"a","toolName":"search_docs","dependsOn":["b"]},{"id":"b","toolName":"summarize","dependsOn":["a"]}]}""")
        }
        val fallback = AgentPlanner(cyclicModel, tools).createPlan("先检查日志然后生成报告")
        assertEquals(2, fallback.steps.size)
        assertEquals(listOf("s1"), fallback.steps[1].dependsOn)
    }

    @Test
    fun supervisorReplansOnFailureAndVerifiesCompletion() {
        var failOnce = true
        val tools = FakeTools(listOf("primary_fetch", "backup_fetch")) { req ->
            if (req.toolName == "primary_fetch" && failOnce) {
                failOnce = false
                ToolExecutionResult(false, "timeout", errorCode = "TIMEOUT", retryable = true)
            } else {
                ToolExecutionResult(true, "fetched data via ${req.toolName}")
            }
        }
        val model = FakeModel { sys, _ ->
            if (sys.contains("重规划器")) {
                Result.success("""{"rationale":"切换备用拉取工具","steps":[{"id":"s1_backup","title":"备用拉取","toolName":"backup_fetch","dependsOn":[]}]}""")
            } else {
                Result.success("""{"rationale":"主路径拉取","steps":[{"id":"s1","title":"主拉取","toolName":"primary_fetch","dependsOn":[]}]}""")
            }
        }
        val planner = AgentPlanner(model, tools)
        val supervisor = AgentSupervisor(
            toolExecutor = tools,
            planner = planner,
            approvalGate = object : Part2ApprovalGate {
                override fun requestApproval(actionTitle: String, riskReason: String, detail: String) = true
            }
        )
        val plan = planner.createPlan("拉取发布说明")
        val res = supervisor.execute(plan)
        assertEquals(AgentRunStatus.COMPLETED, res.status)
        assertTrue(res.verifiedCompletion)
        assertEquals(1, res.checkpoint.replanCount)
        assertTrue(res.checkpoint.trace.any { it.eventType == "REPLAN" })
        assertTrue(res.checkpoint.trace.any { it.eventType == "VERIFIED" })
    }

    @Test
    fun checkpointRoundTripResumesWithoutRerunningCompletedSteps() {
        val tools = FakeTools(listOf("step_tool")) { req ->
            ToolExecutionResult(true, "done:${req.toolName}")
        }
        val model = FakeModel { _, _ -> Result.failure(IllegalStateException("offline")) }
        val planner = AgentPlanner(model, tools)

        var allowApproval = false
        val gate = object : Part2ApprovalGate {
            override fun requestApproval(actionTitle: String, riskReason: String, detail: String) = allowApproval
        }
        val supervisor = AgentSupervisor(tools, planner, gate)

        val plan = AgentPlan(
            taskId = "task-resume-1",
            goal = "先备份后发送通知",
            steps = listOf(
                AgentPlanStep("s1", "本地备份", "step_tool", argsJson = """{"op":"backup"}""", isHighRisk = false),
                AgentPlanStep("s2", "发送通知", "step_tool", argsJson = """{"op":"send"}""", dependsOn = listOf("s1"), isHighRisk = true)
            )
        )
        val paused = supervisor.execute(plan)
        assertEquals(AgentRunStatus.PAUSED_FOR_APPROVAL, paused.status)
        assertEquals(setOf("s1"), paused.checkpoint.completedStepIds)
        assertEquals(1, tools.executedRequests.size)

        // 序列化断点再反序列化恢复，并授权高风险步骤
        val json = paused.checkpoint.toJson()
        val restored = AgentCheckpoint.fromJson(json)
        assertNotNull(restored)

        allowApproval = true
        val resumed = supervisor.resume(restored!!)
        assertEquals(AgentRunStatus.COMPLETED, resumed.status)
        assertEquals(setOf("s1", "s2"), resumed.checkpoint.completedStepIds)
        // 总共只执行了 2 次，s1 没有被重复执行
        assertEquals(2, tools.executedRequests.size)
        assertTrue(tools.executedRequests.last().argsJson.contains("send"))
    }

    @Test
    fun supervisorStopsOnCancellationAndOscillationLoop() {
        // 1. 取消信号测试
        val cancelTools = FakeTools(listOf("noop")) { ToolExecutionResult(true, "ok") }
        val cancelModel = FakeModel { _, _ -> Result.failure(IllegalStateException("offline")) }
        val cancelSupervisor = AgentSupervisor(
            cancelTools,
            AgentPlanner(cancelModel, cancelTools),
            object : Part2ApprovalGate {
                override fun requestApproval(actionTitle: String, riskReason: String, detail: String) = true
            }
        )
        val cancelledRes = cancelSupervisor.execute(
            AgentPlan("t-cancel", "测试取消", listOf(AgentPlanStep("s1", "步骤1", "noop"))),
            cancelSignal = object : Part2CancelSignal {
                override fun isCancelled() = true
            }
        )
        assertEquals(AgentRunStatus.CANCELLED, cancelledRes.status)
        assertFalse(cancelledRes.verifiedCompletion)

        // 2. 多签名震荡防死循环测试：A 失败 -> 重规划返回 A（重复相同工具和参数） -> LOOP_STOPPED
        val loopTools = FakeTools(listOf("tool_a")) {
            ToolExecutionResult(false, "still failing")
        }
        val loopModel = FakeModel { _, _ ->
            Result.success("""{"rationale":"再次尝试 tool_a","steps":[{"id":"s1_retry","title":"重试A","toolName":"tool_a","argsJson":"{\"k\":1}"}]}""")
        }
        val loopSupervisor = AgentSupervisor(
            loopTools,
            AgentPlanner(loopModel, loopTools),
            object : Part2ApprovalGate {
                override fun requestApproval(actionTitle: String, riskReason: String, detail: String) = true
            },
            maxReplans = 3
        )
        val loopPlan = AgentPlan(
            "t-loop",
            "测试死循环保护",
            listOf(AgentPlanStep("s1", "执行A", "tool_a", argsJson = """{"k":1}"""))
        )
        val loopRes = loopSupervisor.execute(loopPlan)
        assertEquals(AgentRunStatus.LOOP_STOPPED, loopRes.status)
        assertTrue(loopRes.checkpoint.trace.any { it.eventType == "LOOP_STOPPED" })
    }

    @Test
    fun coordinatorInjectsMemoryAndSavesVerifiedExperienceOnly() {
        val mem = LongTermMemorySystem()
        mem.upsert(
            category = MemoryCategory.USER_PREFERENCE,
            key = "doc_lang",
            content = "文档报告默认使用中文简洁条目格式",
            importance = 0.85,
            confidence = 0.9
        )
        val model = FakeModel { _, _ ->
            Result.success("""{"rationale":"生成中文报告","steps":[{"id":"s1","title":"写入报告","toolName":"doc_writer","dependsOn":[]}]}""")
        }
        val tools = FakeTools(listOf("doc_writer")) {
            ToolExecutionResult(true, "已生成报告")
        }
        val planner = AgentPlanner(model, tools)
        val supervisor = AgentSupervisor(
            tools,
            planner,
            object : Part2ApprovalGate {
                override fun requestApproval(actionTitle: String, riskReason: String, detail: String) = true
            }
        )
        val coordinator = Part2MemoryAgentCoordinator(mem, planner, supervisor)
        val res = coordinator.runGoal("编写文档报告")
        assertEquals(AgentRunStatus.COMPLETED, res.status)
        assertTrue(model.lastSystemPrompt.contains("文档报告默认使用中文简洁条目格式"))

        // 验证已将成功结果沉淀为 TASK_EXPERIENCE
        val exp = mem.activeEntries().filter { it.category == MemoryCategory.TASK_EXPERIENCE }
        assertEquals(1, exp.size)
        assertEquals("agent_verified", exp.first().source)
        assertTrue(exp.first().content.contains("doc_writer"))
    }
}
