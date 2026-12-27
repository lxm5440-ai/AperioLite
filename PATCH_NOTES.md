# AperioLite 8 项性能优化增量包（v2 累计版）

基于 `AperioLite-main (9).zip` 制作，累计包含 v1 + v2 全部 8 个新增/修改 Kotlin 源码文件，直接覆盖解压到仓库根目录即可（无需再解压 v1）。

## 本版（v2）新增改动

1. **`MainActivity.kt` — 真·自动切换备用模型（Strict Safe Fallback）**
   - `streamChat(...)` 新增可选默认参数 `fallbackUsed: Boolean = false`（向后兼容）。
   - 新增内联 `tryFallbackModel(reason, emittedChunk, hasToolCalls)`：
     - 严格守卫：仅在 `!fallbackUsed && !emittedChunk && !hasToolCalls` 时触发最多 1 次切换，绝不无限循环、绝不拼接第二份完整答案。
     - 通过 `ModelRouter.pickHealthyFallback(...)` 跳过冷却中模型，强制经 `OutboundSecurityGuard.canFallbackToProvider` 校验隐私边界。
   - 已接入 `onFailure`（网络/超时）与 `onResponse`（429/408/5xx）路径。

2. **`ToolPipeline.kt` — 安全只读并行工具队列入口**
   - 新增严格只读白名单判定 `isParallelSafeReadItem(item)`（仅 `Risk.SAFE` 且命中只读查询类工具名/前缀，排除所有写/删/发/打开应用/点击 UI 工具）。
   - 新增 `runQueueReadParallel(...)`：仅当 ≥2 项且全部满足只读安全条件时在 `AppExecutors.io` 上并行执行并按原顺序汇总；只要包含任意非只读或高风险项，自动无缝回退到原 `runQueue(...)` 严格串行。

## 已包含的 v1 改动
- `ModelRouter.kt`（新增）：指数退避 Cooldown、健康候选筛选、流式安全回退判定。
- `SharedHttp.kt`：连接池扩容（10 连接 / 5 分钟，maxRequests=40，maxRequestsPerHost=10）、`Timeouts.CHAT_FAST_FAIL` 预设、`connectionStats()`。
- `Prewarm.kt`：`warmAll(baseUrls)` 批量去重预热主+备用 origin、`Connection: keep-alive`、记录表上限保护。
- `Core.kt`：`CapabilityScanner.invalidateIfOlderThan(60_000L)` 保护高频扫描缓存。
- `ToolOrchestrator.kt`：`isParallelSafeReadStep`、`groupParallelBatches`、`executePlanParallel`。
- `DataGuards.kt`：`historyForModel` 新增可选 `autoCompactDropped = true` 本地零延迟上下文压缩锚点。
- `MainActivity.kt`：SSE 首字放行优化、`onResume()` 缓存 TTL 保护、`warmModel()` 批量预热、`ModelRouter` 健康度记录与流式中途断线保护。

## 校验说明
- 8 个 Kotlin 文件均已通过唯一文本锚点匹配与括号语法平衡校验。
- 当前沙盒无 Android SDK / 联网 Gradle 环境，未执行实机编译测试，覆盖解压后请运行 `./gradlew` 构建与回归验证。
