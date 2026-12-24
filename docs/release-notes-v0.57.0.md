# Aperio v0.57.0（versionCode 267）— 全面核查闭环版

本版本基于全仓逐点审计结果，修复并补齐了 v0.56.0 中发现的 **5 处真实遗漏与优先级缺陷**，让四条工具循环、确认弹窗与跨轮账本真正全链路对齐。

## 本次核查并闭环的问题

1. **修复 `MainActivity.kt` 确认来源摘要的 Kotlin 运算符优先级 bug**
   - 原先 `"..." + if (rest.isNotEmpty()) "（后面还有 N 个）" else "" + "｜" + scopeNote` 在队列还有后续工具时，`scopeNote` 会被 `else` 分支吞掉。已改为独立 `restHint`，确保来源与范围码始终显示。
2. **修复 `cancelPending()` 未清理 `pendingRunItem` / `pendingConfirmScopeNote`**
   - 用户取消或 120 秒超时拒绝后立即清零，杜绝下一条确认弹窗串显示旧的来源范围码或残留 `typedArgs`。
3. **确认弹窗 UI 直接展示来源与范围码（`ui/AppDialogs.kt`）**
   - 在 `Dialog` 内 `tool.describe(text)` 上方渲染 `pendingConfirmScopeNote`，用户直接看到「原因｜来源工具｜范围码」。
4. **第 4 条工具循环补齐 `A→B→A` 震荡防空转（`ui/AppDialogsPart2.kt`）**
   - 此前漏掉的「重新生成」循环（`regenChat`）现已与主聊天、语音通话、悬浮窗唤醒循环完全一致，四路全部接入 `isToolLoopNoProgressWindow(...)` 与 `AgentHarness.TOOL_LOOP_ABA_HINT`。
5. **四路真实 `round` 全链路透传**
   - `MainActivity.executeToolQueue(...)`、`MainActivity` 主循环（`loopRound + 1`）、通话循环（`callLoopRound + 1`）、`FloatingDot` 唤醒循环（`wakeLoopRound + 1`）以及 `AppDialogsPart2` 重新生成循环（`loopRound + 1`）现全部将真实轮次透传至 `ToolPipeline.runQueue` → `runToolQueueSequential` → `AgentToolLedger` 与 `AgentRunCheckpoint`。

## 仍保持独立的预留模块（如实说明）

- `core/ToolMessageProtocol.kt`（OpenAI / Anthropic / Gemini 原生 `role=tool` 配对数组构建与预算裁剪）与 `core/AgentLoopController.kt`（纯 Kotlin 循环决策状态机）均已编写并通过单测定义，但未强行改写现有 `AnthropicNative.kt` / `GeminiNative.kt` 的稳定 SSE 解析路径，避免无真机环境下的大面积回归风险；当前生产链路继续使用带来源边界标记的 `toolLoopObservation(...)` 与 `[跨轮工具账本]`。
- 当前沙箱不含 `gradle` / `kotlinc`，请在 Android Studio 或 CI 执行完整构建与 JUnit（含 `AgentHarnessFusionTest`）后覆盖安装真机验收。
