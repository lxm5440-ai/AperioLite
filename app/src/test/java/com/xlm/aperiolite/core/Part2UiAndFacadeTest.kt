package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.MemoryCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class Part2UiAndFacadeTest {

    private fun tempDir(): File =
        Files.createTempDirectory("aperiolite_part2_facade").toFile()

    @Test
    fun modelOutcomeVerifierChecksExpectationAndFallsBackWhenOffline() {
        val plan = AgentPlan(
            taskId = "tv1",
            goal = "生成汇总",
            steps = listOf(AgentPlanStep("s1", "汇总", "writer", expectedOutcome = "包含结论和行动项"))
        )
        val outputs = mapOf("s1" to "只有开头")

        val failVerifier = ModelOutcomeVerifier(object : Part2ModelCaller {
            override fun complete(systemPrompt: String, userPrompt: String, requireJson: Boolean): Result<String> =
                Result.success("FAIL")
        })
        assertFalse(failVerifier.verify(plan, outputs))

        val passVerifier = ModelOutcomeVerifier(object : Part2ModelCaller {
            override fun complete(systemPrompt: String, userPrompt: String, requireJson: Boolean): Result<String> =
                Result.success("PASS")
        })
        assertTrue(passVerifier.verify(plan, outputs))

        // 模型离线时安全回退为基础非空校验
        val offlineVerifier = ModelOutcomeVerifier(object : Part2ModelCaller {
            override fun complete(systemPrompt: String, userPrompt: String, requireJson: Boolean): Result<String> =
                Result.failure(IllegalStateException("offline"))
        })
        assertTrue(offlineVerifier.verify(plan, outputs))
    }

    @Test
    fun runtimeFactoryAndUiControllerManageFullLifecycle() {
        val dir = tempDir()
        try {
            var approve = false
            val progressSeen = ArrayList<AgentProgress>()
            val bundle = Part2RuntimeFactory.create(
                baseStorageDir = dir,
                modelCall = { sys, _, _ ->
                    if (sys.contains("任务规划器")) {
                        Result.success(
                            """{"rationale":"两步完成","steps":[
                              {"id":"s1","title":"查询数据","toolName":"query","isHighRisk":false},
                              {"id":"s2","title":"发送邮件","toolName":"mail","dependsOn":["s1"],"isHighRisk":true}
                            ]}"""
                        )
                    } else {
                        Result.success("PASS")
                    }
                },
                listTools = { listOf("query", "mail") },
                executeTool = { req -> ToolExecutionResult(true, "result:${req.toolName}") },
                requestApproval = { _, _, _ -> approve },
                onProgress = { progressSeen += it },
                useModelVerifier = true
            )

            val ui = Part2UiController(
                memory = bundle.memory,
                memoryStore = bundle.memoryStore,
                checkpointStore = bundle.checkpointStore,
                coordinator = bundle.coordinator
            )

            val paused = bundle.coordinator.runGoal("以后请使用简洁列表。查询后发送邮件")
            assertEquals(AgentRunStatus.PAUSED_FOR_APPROVAL, paused.status)
            assertTrue(progressSeen.isNotEmpty())

            val state1 = ui.snapshot()
            assertEquals(1, state1.checkpoints.size)
            assertEquals(1, state1.memories.size)
            val memId = state1.memories.first().id

            // UI 层纠错记忆并持久化
            assertTrue(ui.correctMemory(memId, "以后请使用简洁中文列表").isSuccess)
            assertEquals("以后请使用简洁中文列表", ui.snapshot(query = "中文列表").memories.first().content)

            // UI 层授权后恢复断点
            approve = true
            val resumed = ui.resumeCheckpoint(paused.checkpoint.taskId)
            assertNotNull(resumed)
            assertEquals(AgentRunStatus.COMPLETED, resumed!!.status)
            assertTrue(resumed.verifiedCompletion)

            val state2 = ui.snapshot()
            assertTrue(state2.checkpoints.isEmpty())
            assertEquals(AgentRunStatus.COMPLETED, state2.lastStatus)
            assertTrue(state2.lastTrace.any { it.eventType == "VERIFIED" })
            assertTrue(state2.memories.any { it.category == MemoryCategory.TASK_EXPERIENCE })

            // UI 层遗忘 + 清理
            assertTrue(ui.forgetMemory(state2.memories.first().id))
            val cleaned = ui.cleanupMemories()
            assertEquals(1, cleaned.removedForgotten)
        } finally {
            dir.deleteRecursively()
        }
    }
}
