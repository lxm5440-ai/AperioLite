# AperioLite 8 项性能优化增量包（最终完整版）

基于 `AperioLite-main (9).zip` 制作，仅包含 8 个新增/修改 Kotlin 源码文件，直接覆盖解压到仓库根目录即可（已累计包含全部 v1 + v2 + 最终接线改动，无需叠加旧包）。

## 8 项全部完成清单

1. **SSE 逐字流式输出（首字提速）** — `MainActivity.kt`
   - 保留 `【` 标注开头与 `RefusalGuard.maybeRefusalPrefix` 安全扣留，非可疑前缀下无工具 6 字 / 带工具 12 字（或 20 字遇标点）立即放行；保留结束后的全量 `FakeToolCallGuard` / `RefusalGuard` 兜底。

2. **回前台预热连接（主 + 备用候选）** — `Prewarm.kt`、`MainActivity.kt`
   - 新增 `Prewarm.warmAll(baseUrls)` 批量去重预热（单批上限 3 个，45s 防抖，无密钥 `HEAD` + `Connection: keep-alive`），`last` 表超 24 项自动清理。
   - `MainActivity.warmModel()` 一并预热主模型与前 2 个备用模型 origin。

3. **提示词瘦身、减少工具** — 保持既有 `ModelShortlist.pick`
   - 按原话动态短名单（默认 32 / heavy 48 / widen 64），不删核心系统规则、不削弱模型推理与工具选择能力。

4. **上下文压缩（本地零延迟锚点）** — `DataGuards.kt`
   - `historyForModel` 新增可选默认参数 `autoCompactDropped: Boolean = true`（向后兼容）。
   - 无显式前导且超额丢弃 ≥2 条旧消息时，自动提炼最初目标与近期被挤掉的要求/结论为精简摘要锚点。

5. **高频缓存** — `Core.kt`、`MainActivity.kt`
   - `CapabilityScanner` 新增 `invalidateIfOlderThan(60_000L)`，`onResume()` 不再无条件清掉 5 分钟高频扫描缓存；权限/设置变更仍走 `invalidate()` 强刷。

6. **超时自动换模型 + 冷却 + 流式断线保护** — `ModelRouter.kt`（新增）、`MainActivity.kt`
   - 指数退避 Cooldown（30s → 60s → 120s，上限 5 分钟），任一成功立即解除冷却。
   - `streamChat` 新增 `fallbackUsed: Boolean = false` 与 `tryFallbackModel(...)`：严格仅在 `!fallbackUsed && !emittedChunk && !hasToolCalls` 时最多切换 1 次健康备用模型；跨供应商回退强制经 `OutboundSecurityGuard.canFallbackToProvider` 校验隐私边界。
   - 流式中途断开且已输出内容时，明确保留已输出文本并提示未重复请求备用模型。

7. **安全并行工具** — `ToolOrchestrator.kt`、`ToolPipeline.kt`、`MainActivity.kt`
   - `ToolOrchestrator` 新增 `isParallelSafeReadStep`、`groupParallelBatches`、`executePlanParallel`（保留原 `executePlan` 不变）。
   - `ToolPipeline` 新增严格只读白名单 `isParallelSafeReadItem` 与 `runQueueReadParallel`（仅 `Risk.SAFE` 只读查询工具并发，含写/删/发/确认/高风险项自动无缝回退串行）。
   - `MainActivity.runToolQueue` 已直接接入 `ToolPipeline.runQueueReadParallel`。

8. **连接复用** — `SharedHttp.kt`
   - 连接池扩容至 `ConnectionPool(10, 5, TimeUnit.MINUTES)`，`maxRequests = 40`、`maxRequestsPerHost = 10`。
   - 新增 `Timeouts.CHAT_FAST_FAIL = longArrayOf(8, 30, 20, 45)` 命名预设与 `connectionStats()` 观测。

## 包含文件
- `app/src/main/java/com/xlm/aperiolite/core/Core.kt`
- `app/src/main/java/com/xlm/aperiolite/core/ModelRouter.kt`（新增）
- `app/src/main/java/com/xlm/aperiolite/core/Prewarm.kt`
- `app/src/main/java/com/xlm/aperiolite/core/SharedHttp.kt`
- `app/src/main/java/com/xlm/aperiolite/core/ToolOrchestrator.kt`
- `app/src/main/java/com/xlm/aperiolite/data/DataGuards.kt`
- `app/src/main/java/com/xlm/aperiolite/tools/ToolPipeline.kt`
- `app/src/main/java/com/xlm/aperiolite/ui/MainActivity.kt`
- `PATCH_NOTES.md`

## 校验说明
- 8 个 Kotlin 文件均已通过唯一锚点精确匹配与括号语法平衡校验。
- 沙盒无 Android SDK / 联网 Gradle 环境，未执行 `./gradlew` 实机编译测试，覆盖解压后请运行一次构建与回归测试。
