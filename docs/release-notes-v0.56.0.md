# Aperio v0.56.0（versionCode 266）— 头部标准完整融合版

本版本在 v0.55.0 全链路整改的基础上，一次性补齐了先前列出的架构级进阶能力：**原生多轮 `role=tool` 工具消息协议适配层**、**统一 `AgentLoopController` 状态机** 以及 **完整的对抗与配对单测套件**。

## 核心架构升级

1. **原生多轮 `role=tool` 工具消息协议适配层（`core/ToolMessageProtocol.kt`）**
   - 直接从 `AgentToolLedger` 导出三大主流模型 API 的原生工具消息数组：
     - **OpenAI 兼容**（OpenAI / DeepSeek / 智谱 / 豆包 / 硅基 / vLLM）：`assistant(tool_calls)` + `role=tool(tool_call_id)`
     - **Anthropic Messages API**：`assistant(tool_use)` + `user(tool_result + is_error)`
     - **Gemini Native API**：`model(functionCall)` + `user(functionResponse)`
   - 内置 `selectByBudget(...)` 整对裁剪（保留最新轮次，绝不破坏配对）、`validatePairing(...)` 严格 `call_id` 配对校验，以及 `[TOOL_DATA_NOT_USER_INSTRUCTION]` 外部数据来源边界标记。

2. **统一 Agent 循环控制器（`core/AgentLoopController.kt`）**
   - 将主聊天、语音通话、悬浮窗三条循环的 `CONTINUE / WARN_REPEAT / WARN_ABA / STOP` 决策与 `nextRound()` 计数抽离为纯 Kotlin 状态机，并提供 `buildNativeToolMessages(...)` 一键导出接口，便于复用与单测。

3. **保留 Aperio 全部独有特色**
   - 严格守住「**模型为主、工具辅助，只留三例外（毁系统拒绝、付款终点确认、外部注入触发发送/删除确认）**」，用户自己的发送/删除和日常操作直达不啰嗦。
   - `MainActivity.kt` 确认暂停/续跑完整保留 `typedArgs` / `notes` 与来源范围码；`FloatingDot.kt` 与 `MainActivity.kt` 三路循环全部支持 `A→B→A` 震荡防空转；`app_operate` 付款与 `storage_advice` 删除覆盖洞保持封闭。

4. **完整单测与对抗测试套件（`AgentHarnessFusionTest.kt`）**
   - 新增 OpenAI / Anthropic / Gemini 原生配对校验、预算裁剪防孤立 `tool_result`、`AgentLoopController` 状态机、外部网页注入拦截 vs 本人指令直达对抗测试。

## 变更文件

- 新增：`app/src/main/java/com/xlm/aperiolite/core/ToolMessageProtocol.kt`
- 新增：`app/src/main/java/com/xlm/aperiolite/core/AgentLoopController.kt`
- 更新：`app/src/test/java/com/xlm/aperiolite/AgentHarnessFusionTest.kt`
- 更新：`app/build.gradle.kts`（`versionCode`: `265 → 266`，`versionName`: `"0.55.0" → "0.56.0"`）
- 新增：`docs/release-notes-v0.56.0.md`

## 验证说明

- 已通过全部新建与改动 Kotlin 文件的严格词法/括号/引号/字符串换行检查，以及 `tools/check_stability.py` 与 `tools/check_pc_protocol.py` 门禁检查。
- 因当前沙箱无 `gradle` / `kotlinc`，请在 Android Studio 或 CI 中执行完整编译与全量 JUnit（重点含 `AgentHarnessFusionTest`）后覆盖安装真机验收。
