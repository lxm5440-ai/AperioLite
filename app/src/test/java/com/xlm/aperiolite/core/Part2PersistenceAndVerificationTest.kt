package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.LongTermMemorySystem
import com.xlm.aperiolite.data.MemoryCategory
import com.xlm.aperiolite.data.Part2CheckpointFileStore
import com.xlm.aperiolite.data.Part2MemoryFileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class Part2PersistenceAndVerificationTest {

    private fun tempDir(): File =
        Files.createTempDirectory("aperiolite_part2_test").toFile()

    @Test
    fun memoryFileStoreSavesAtomicallyAndBacksUpCorruptedFile() {
        val dir = tempDir()
        try {
            val fileStore = Part2MemoryFileStore(dir)
            val mem1 = LongTermMemorySystem()
            mem1.upsert(
                category = MemoryCategory.USER_PREFERENCE,
                key = "lang",
                content = "默认使用中文回复",
                importance = 0.8,
                confidence = 0.9
            )
            val saveRes = fileStore.save(mem1)
            assertTrue(saveRes.isSuccess)
            assertTrue(fileStore.exists())

            val mem2 = LongTermMemorySystem()
            val loadReport = fileStore.loadInto(mem2)
            assertTrue(loadReport.compatible)
            assertEquals(1, loadReport.imported)
            assertEquals("默认使用中文回复", mem2.activeEntries().first().content)

            // 模拟损坏的本地备份文件，应保留 .corrupt 副本并安全返回 compatible = false
            File(dir, "long_term_memory_v1.json").writeText("{broken json!!!")
            val mem3 = LongTermMemorySystem()
            val badReport = fileStore.loadInto(mem3)
            assertFalse(badReport.compatible)
            assertTrue(File(dir, "long_term_memory_v1.json.corrupt").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun checkpointFileStoreSanitizesTaskIdsAndSupportsListDeletePrune() {
        val dir = tempDir()
        try {
            val store = Part2CheckpointFileStore(dir)
            val cp1 = AgentCheckpoint(
                taskId = "../evil/task 1",
                goal = "测试路径安全",
                plan = AgentPlan(taskId = "../evil/task 1", goal = "测试路径安全", steps = emptyList()),
                completedStepIds = setOf("s1"),
                stepOutputs = mapOf("s1" to "ok"),
                executedSignatures = emptySet(),
                replanCount = 0,
                trace = listOf(AgentTraceEvent("s1", "t", "SUCCEEDED", "ok", timestampMs = 100L))
            )
            assertTrue(store.save(cp1).isSuccess)
            // 确保没有逃逸出 storageDir
            val createdFiles = dir.listFiles().orEmpty()
            assertEquals(1, createdFiles.size)
            assertTrue(createdFiles.first().name.startsWith("cp_"))
            assertFalse(createdFiles.first().name.contains("/"))

            val loaded = store.load("../evil/task 1")
            assertNotNull(loaded)
            assertEquals(setOf("s1"), loaded!!.completedStepIds)

            val cp2 = cp1.copy(
                taskId = "task-2",
                trace = listOf(AgentTraceEvent("s1", "t", "SUCCEEDED", "ok", timestampMs = 500L))
            )
            store.save(cp2)
            val list = store.listAll()
            assertEquals(2, list.size)
            // 最新的排在前面
            assertEquals("task-2", list.first().taskId)

            assertTrue(store.delete("task-2"))
            assertNull(store.load("task-2"))

            // 清理过期断点
            val remainingFile = dir.listFiles().orEmpty().first()
            remainingFile.setLastModified(1000L)
            assertEquals(1, store.pruneOlderThan(maxAgeMs = 5000L, nowMs = 100_000L))
            assertTrue(store.listAll().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun supervisorEmitsProgressAutoPersistsAndVerifiesOutcomes() {
        val dir = tempDir()
        try {
            val cpStore = Part2CheckpointFileStore(dir)
            val events = ArrayList<AgentProgress>()
            val listener = object : AgentProgressListener {
                override fun onProgress(progress: AgentProgress) {
                    events += progress
                }
            }

            val tools = object : Part2ToolExecutor {
                override fun listAvailableTools() = listOf("doc_tool")
                override fun execute(request: ToolExecutionRequest) =
                    ToolExecutionResult(true, "Error: upstream returned 502")
            }
            val model = object : Part2ModelCaller {
                override fun complete(systemPrompt: String, userPrompt: String, requireJson: Boolean) =
                    Result.failure<String>(IllegalStateException("offline"))
            }
            val planner = AgentPlanner(model, tools)
            val supervisor = AgentSupervisor(
                toolExecutor = tools,
                planner = planner,
                approvalGate = object : Part2ApprovalGate {
                    override fun requestApproval(actionTitle: String, riskReason: String, detail: String) = true
                },
                checkpointStore = cpStore,
                progressListener = listener
            )
            val plan = AgentPlan(
                taskId = "t-verify",
                goal = "生成汇总文档",
                steps = listOf(AgentPlanStep("s1", "写入文档", "doc_tool"))
            )
            val res = supervisor.execute(plan)
            // 工具虽然返回 success=true，但输出以 Error: 开头，默认核验器应判定未通过核验并保留断点
            assertEquals(AgentRunStatus.COMPLETED, res.status)
            assertFalse(res.verifiedCompletion)
            assertNotNull(cpStore.load("t-verify"))
            assertTrue(events.any { it.eventType == "STARTED" })
            assertTrue(events.any { it.eventType == "SUCCEEDED" })
            assertTrue(events.any { it.eventType == "VERIFIED" && it.status == AgentRunStatus.COMPLETED })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun coordinatorSurvivesSimulatedRestartWithPersistedMemoryAndCheckpoint() {
        val dir = tempDir()
        try {
            val memDir = File(dir, "mem")
            val cpDir = File(dir, "cp")
            val memStore = Part2MemoryFileStore(memDir)
            val cpStore = Part2CheckpointFileStore(cpDir)

            var approveHighRisk = false
            val gate = object : Part2ApprovalGate {
                override fun requestApproval(actionTitle: String, riskReason: String, detail: String) = approveHighRisk
            }
            val tools = object : Part2ToolExecutor {
                override fun listAvailableTools() = listOf("backup_tool", "send_tool")
                override fun execute(request: ToolExecutionRequest) =
                    ToolExecutionResult(true, "ok:${request.toolName}")
            }
            val model = object : Part2ModelCaller {
                override fun complete(systemPrompt: String, userPrompt: String, requireJson: Boolean) =
                    Result.success(
                        """{"rationale":"先备份再发送","steps":[
                          {"id":"s1","title":"本地备份","toolName":"backup_tool","isHighRisk":false},
                          {"id":"s2","title":"发送通知","toolName":"send_tool","dependsOn":["s1"],"isHighRisk":true}
                        ]}"""
                    )
            }

            // 第一个实例：提取偏好、完成 s1、在 s2 等待授权并落盘断点
            val mem1 = LongTermMemorySystem()
            val planner1 = AgentPlanner(model, tools)
            val sup1 = AgentSupervisor(tools, planner1, gate, checkpointStore = cpStore)
            val coord1 = Part2MemoryAgentCoordinator(mem1, planner1, sup1, memStore, cpStore)
            val paused = coord1.runGoal("以后请尽量简短回复。备份后发送通知")
            assertEquals(AgentRunStatus.PAUSED_FOR_APPROVAL, paused.status)
            assertEquals(1, coord1.listResumableCheckpoints().size)

            // 模拟应用重启：全新的内存与协调器实例
            val mem2 = LongTermMemorySystem()
            val planner2 = AgentPlanner(model, tools)
            approveHighRisk = true
            val sup2 = AgentSupervisor(tools, planner2, gate, checkpointStore = cpStore)
            val coord2 = Part2MemoryAgentCoordinator(mem2, planner2, sup2, memStore, cpStore)
            coord2.loadPersistedMemory()
            assertTrue(mem2.activeEntries().any { it.category == MemoryCategory.USER_PREFERENCE })

            val resumed = coord2.resumeTask(paused.checkpoint.taskId)
            assertNotNull(resumed)
            assertEquals(AgentRunStatus.COMPLETED, resumed!!.status)
            assertTrue(resumed.verifiedCompletion)
            // 核验通过后应自动清理已完成的断点文件
            assertTrue(coord2.listResumableCheckpoints().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
