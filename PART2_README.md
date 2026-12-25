# AperioLite 第二部分（长期记忆与 Agent 系统）最终完整交付包

本压缩包包含第二部分全部 12 个独立 Kotlin 文件（8 个实现 + 4 个单测），未修改第一部分核心模块（`MainActivity.kt`、`Ap1PackTools.kt`、`MailConnectors.kt`、`AndroidManifest.xml`、`ToolPipeline.kt`、`Memory.kt`、`Store.kt`、`AgentLoopController.kt`、`SharedHttp.kt`、`HostGuard.kt`），零新增第三方依赖。

## 完整文件清单

### 生产代码（8 个）
1. `app/src/main/java/com/xlm/aperiolite/core/Part2Contracts.kt` — 与第一部分的最小稳定契约。
2. `app/src/main/java/com/xlm/aperiolite/data/LongTermMemorySystem.kt` — 长期记忆全功能引擎（分类、敏感拦截、权限隔离、去重、冲突取代链、纠错、遗忘、清理、本地提取、摘要、时间衰减混合检索、上下文注入、JSON 容错导入导出、旧版 `MemoryItem` 桥接）。
3. `app/src/main/java/com/xlm/aperiolite/data/Part2FileStore.kt` — 纯 `java.io.File` 原子落盘记忆仓库与断点仓库（损坏 `.corrupt` 备份、`taskId` 路径防穿越、过期清理）。
4. `app/src/main/java/com/xlm/aperiolite/core/AgentPlanner.kt` — 目标拆解（模型 JSON + 确定性回退）、Kahn 拓扑排序与循环依赖检测、动态重规划。
5. `app/src/main/java/com/xlm/aperiolite/core/AgentSupervisor.kt` — 多轮自主执行、断点自动落盘与恢复、结构化轨迹、实时进度回调、高风险授权门控、多签名震荡防死循环、协作式取消、可插拔完成核验。
6. `app/src/main/java/com/xlm/aperiolite/core/Part2MemoryAgentCoordinator.kt` — 记忆与 Agent 协同门面（自动偏好提取、记忆注入、仅在核验通过后沉淀 `TASK_EXPERIENCE`、断点恢复列表）。
7. `app/src/main/java/com/xlm/aperiolite/core/Part2IntegrationFacade.kt` — `ModelOutcomeVerifier`（基于 `expectedOutcome` 的语义级完成核验 + 离线回退）与 `Part2RuntimeFactory`（传入 4 组函数适配器和 `filesDir` 一键装配）。
8. `app/src/main/java/com/xlm/aperiolite/core/Part2UiController.kt` — 无 Compose 强依赖的 UI 状态快照与控制器（记忆检索/纠错/遗忘/清理、执行进度与轨迹、断点列表/恢复/删除）。

### 单元测试（4 个）
9. `app/src/test/java/com/xlm/aperiolite/data/LongTermMemorySystemTest.kt`
10. `app/src/test/java/com/xlm/aperiolite/core/AgentPart2IntegrationTest.kt`
11. `app/src/test/java/com/xlm/aperiolite/core/Part2PersistenceAndVerificationTest.kt`
12. `app/src/test/java/com/xlm/aperiolite/core/Part2UiAndFacadeTest.kt`

## 集成示例（第一部分定稿后接入）

```kotlin
val bundle = Part2RuntimeFactory.create(
    baseStorageDir = File(context.filesDir, "part2"),
    modelCall = { sys, user, json -> /* 转发到第一部分统一模型接口 */ },
    listTools = { /* 转发到第一部分工具注册表 */ },
    executeTool = { req -> /* 转发到第一部分工具执行器 */ },
    requestApproval = { title, reason, detail -> /* 接入确认弹窗 */ },
    onProgress = { progress -> uiController.onProgressUpdate(progress) },
    useModelVerifier = true
)
val uiController = Part2UiController(
    memory = bundle.memory,
    memoryStore = bundle.memoryStore,
    checkpointStore = bundle.checkpointStore,
    coordinator = bundle.coordinator
)
```

## 本地 / CI 验证命令

```bash
./gradlew :app:testDebugUnitTest \
  --tests "com.xlm.aperiolite.data.LongTermMemorySystemTest" \
  --tests "com.xlm.aperiolite.core.AgentPart2IntegrationTest" \
  --tests "com.xlm.aperiolite.core.Part2PersistenceAndVerificationTest" \
  --tests "com.xlm.aperiolite.core.Part2UiAndFacadeTest"
```
