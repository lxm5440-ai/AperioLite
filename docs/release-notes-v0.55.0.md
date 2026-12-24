# Aperio v0.55.0（versionCode 265）— 全链路大调整整改版

在 v0.54.0 新增 `core/AgentHarness.kt` 融合内核的基础上，本次版本完成了 **端到端全链路接线整改**，彻底打通了 `core/` → `tools/` → `ui/MainActivity.kt` → `ui/FloatingDot.kt` 四层架构，并将先前审计文档（`docs/head-reference-2026-12-24.md`）中遗留的核心缺口一次性闭环。

## 一、核心整改内容（严格保留 AP「模型为主、仅留三例外」规则）

1. **端到端确认检查点与 `typedArgs` 保真（`MainActivity.kt` + `ToolQueue.kt`）**
   - 在 `MainActivity.kt` 中新增 `pendingRunItem: ToolQueueItem.Run?` 与 `pendingConfirmScopeNote`。
   - `onNeedConfirm` 暂停时保存完整 `ToolQueueItem.Run`（保留 `typedArgs`、`notes`）并生成来源与范围摘要（`ExternalTaint.sourceSummary(...)`），直接写入活动状态与追踪步骤。
   - 用户点击「确认执行」续跑时优先恢复完整 `pendingRunItem`，彻底修复续跑丢失 `typedArgs` 与 `notes` 的问题；取消/停止/完成后立即清零，防止确认原因与来源串位。

2. **三路 Agent Loop 全面接入 A-B-A 滑动窗口无进展检测**
   - `MainActivity.kt` **主聊天循环**（`loopReturn`）
   - `MainActivity.kt` **语音通话循环**（`callLoop`）
   - `FloatingDot.kt` **悬浮窗唤醒循环**（`wakeLoop`）
   - 三条链路统一接入 `isToolLoopNoProgressWindow(...)` 与 `AgentHarness.TOOL_LOOP_ABA_HINT`：同时捕获 `A→A` 相邻重复与 `A→B→A` 震荡空转，并保持对真进展（如批量删除个数变化、翻页/下一首）零误杀。

3. **跨轮真实 `round` 透传（`ToolQueue.kt` + `ToolPipeline.kt`）**
   - `runToolQueueSequential` 与 `ToolPipeline.runQueue` 新增向后兼容参数 `round: Int = 1`，真实透传给 `AgentCheckpointStore` 与 `AgentToolLedger`，不再固定写死 `R1`。

4. **三例外覆盖洞与会话隔离（沿用并锁定）**
   - `Tools.kt`：`PAYMENT_FINAL_TOOLS` 覆盖 `app_operate` 付款终点点击，查询类仍直接放行。
   - `ToolGuard.kt`：`isSendOrDelete` 覆盖 `storage_advice` 删除/清理操作，查看存储占用仍直接放行。
   - `AgentHarness` 已注册至 `SessionScope`，切换对话自动清理账本、无进展窗口与检查点，`ExternalTaint` 安全标记仍保持全局独立。

## 二、变更文件清单

- 修改：`app/src/main/java/com/xlm/aperiolite/core/AgentHarness.kt`
- 修改：`app/src/main/java/com/xlm/aperiolite/tools/Tools.kt`
- 修改：`app/src/main/java/com/xlm/aperiolite/tools/ToolGuard.kt`
- 修改：`app/src/main/java/com/xlm/aperiolite/tools/ToolQueue.kt`
- 修改：`app/src/main/java/com/xlm/aperiolite/tools/ToolPipeline.kt`
- 修改：`app/src/main/java/com/xlm/aperiolite/ui/MainActivity.kt`
- 修改：`app/src/main/java/com/xlm/aperiolite/ui/FloatingDot.kt`
- 新增：`app/src/test/java/com/xlm/aperiolite/AgentHarnessFusionTest.kt`
- 修改：`app/build.gradle.kts`（`versionCode`: `264 → 265`，`versionName`: `"0.54.0" → "0.55.0"`）
- 新增：`docs/release-notes-v0.55.0.md`

## 三、验证与诚实说明

- 当前沙箱不含 `gradle` / `kotlinc`，因此未在本地执行 Android 编译与 JUnit。
- 已完成全部改动 Kotlin 文件的词法级括号/引号/字符串配平检查，以及仓库自带 `tools/check_stability.py` 与 `tools/check_pc_protocol.py` 门禁检查。
- 请在 CI 或 Android Studio 中运行完整编译、全量单测（重点包含 `AgentHarnessFusionTest`）与真机回归后再正式覆盖安装。
