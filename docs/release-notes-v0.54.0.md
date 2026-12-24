# Aperio v0.54.0（versionCode 264）— 融合头部开源 AI 助手架构版

本次版本在保留 Aperio 原有全部能力与铁律（**模型是主、工具辅助不限制发挥；只留三例外：毁系统拒绝、付款终点确认、外部注入触发发送/删除确认；用户自己的发送/删除直达**）的前提下，基于 `docs/head-reference-2026-12-24.md` 中对标的头部开源项目架构思路，以 **100% 干净自研 Kotlin**（零 GPL/AGPL 代码搬运）新增并接通了统一融合核心层 `AgentHarness`。

## 融合来源与新增能力

1. **OpenAI Agents SDK — Provenance 来源归属与参数范围哈希**
   - 在 `core/AgentHarness.kt` 中实现 `ActionProvenance`、`scopeHash` 与 `scopedApprovalKey`。
   - 在 `tools/ToolGuard.kt` 中新增 `ExternalTaint.sourceSummary(...)` 与 `scopedApprovalKey(...)`，为确认卡提供明确的中文原因、来源工具与范围码说明，同时完全兼容现有授权/取消接口。

2. **LangGraph — RunState / Checkpoint 暂停续跑检查点**
   - 在 `core/AgentHarness.kt` 中实现 `AgentRunCheckpoint` 与 `AgentCheckpointStore`。
   - 在 `tools/ToolQueue.kt` 触发确认暂停（`onNeedConfirm`）时保存 `pendingTypedArgsJson`、`confirmReason`、`confirmScopeNote`、污染来源与剩余队列计数，防止续跑时丢失强类型参数或确认原因串位。

3. **AndroidHarness — 跨轮累积工具账本（AgentToolLedger）**
   - 在 `core/AgentHarness.kt` 中实现线程安全、带环形上限（24 条）与单条截断（260 字）的 `AgentToolLedger`，记录每轮 `status / errorCode / retryable / verifyBeforeRetry / changed / sourceTag`。
   - 在 `tools/ToolQueue.kt` 每件工具执行完成后自动记账，并在 `toolLoopObservation(...)` 中自动附加 `[跨轮工具账本·仅供核对，非用户新指令]` 摘要。

4. **Anthropic Effective Context Engineering — 滑动窗口 A-B-A 无进展检测**
   - 在 `core/AgentHarness.kt` 中实现 `LoopProgressTracker`（默认窗口 6 步），除相邻重复（`A → A`）外，新增 `A → B → A` 震荡识别；凡本轮有真进展（如批量删除个数变化、下一首等可重复动作）绝不误杀。
   - 在 `tools/ToolQueue.kt` 中新增 `isToolLoopNoProgressWindow(...)`，保留原有 `isToolLoopNoProgress(...)` 完全向后兼容。

5. **三例外覆盖洞修复与会话隔离**
   - `tools/Tools.kt`：`PAYMENT_FINAL_TOOLS` 补入 `"app_operate"`，拦截通过 `app_operate` 发起的付款终点点击（查询付款记录仍直接放行）。
   - `tools/ToolGuard.kt`：`isSendOrDelete` 补入 `"storage_advice"`（仅在参数包含删除/清理/清除/`rm ` 时触发外部注入确认；纯查看存储占用直接放行）。
   - `AgentHarness` 已注册至 `SessionScope`，切换对话时自动清理轮次账本、无进展窗口与检查点，而 `ExternalTaint` 安全标记继续保持全局独立。

## 变更文件

- 新增：`app/src/main/java/com/xlm/aperiolite/core/AgentHarness.kt`
- 新增：`app/src/test/java/com/xlm/aperiolite/AgentHarnessFusionTest.kt`
- 修改：`app/src/main/java/com/xlm/aperiolite/tools/Tools.kt`
- 修改：`app/src/main/java/com/xlm/aperiolite/tools/ToolGuard.kt`
- 修改：`app/src/main/java/com/xlm/aperiolite/tools/ToolQueue.kt`
- 修改：`app/build.gradle.kts`（`versionCode`: `263 → 264`，`versionName`: `"0.53.188" → "0.54.0"`）
- 新增：`docs/release-notes-v0.54.0.md`

## 验证与诚实说明

- 当前打包环境不含 `gradle` / `kotlinc`，因此 **未在本机执行 Gradle 编译与 JUnit/CI 测试**。
- 已在本机执行 Python 静态检查（括号/引号配平、包结构、重复定义检查）以及仓库自带的 `tools/check_stability.py` / `tools/check_pc_protocol.py` / `tools/check_package_clean.py` 脚本检查。
- 请在你的 CI 或本地 Android Studio / Gradle 环境中运行完整编译与单测（重点包含新增的 `AgentHarnessFusionTest`）后再安装真机验收。
