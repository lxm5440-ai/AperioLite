# AperioLite 8 项性能优化增量包

基于 `AperioLite-main (9).zip` 制作，仅包含 7 个新增/修改的 Kotlin 源码文件，直接覆盖解压到仓库根目录即可。

## 包含文件

1. `app/src/main/java/com/xlm/aperiolite/core/ModelRouter.kt`（新增）
   - 吸收 LiteLLM 思路的纯 Kotlin 轻量路由器：指数退避 Cooldown（30s→60s→120s，上限 5 分钟）、健康候选选择、流式安全回退判定 `canSafeFallback(emittedChunk, hasToolCalls)`。
   - 跨供应商回退强制经 `OutboundSecurityGuard.canFallbackToProvider` 校验，含私密上下文未获授权时禁止外发。

2. `app/src/main/java/com/xlm/aperiolite/core/SharedHttp.kt`
   - 连接池扩容至 `ConnectionPool(10, 5, TimeUnit.MINUTES)`，`maxRequests = 40`、`maxRequestsPerHost = 10`（配合并行只读工具减少同主机排队）。
   - 新增 `Timeouts.CHAT_FAST_FAIL = longArrayOf(8, 30, 20, 45)` 命名预设。
   - 新增 `connectionStats()` 观测 `(总连接数, 空闲连接数)`。

3. `app/src/main/java/com/xlm/aperiolite/core/Prewarm.kt`
   - 新增 `warmAll(baseUrls)` 批量去重预热主模型与备用候选 origin（单批上限 3 个，保留 45s 防抖与纯无密钥 `HEAD`）。
   - 为 `last` 记录表增加上限保护（超过 24 项自动清理过期记录），显式带 `Connection: keep-alive`。

4. `app/src/main/java/com/xlm/aperiolite/core/Core.kt`
   - `CapabilityScanner` 新增 `invalidateIfOlderThan(maxAgeMs = 60_000L)`，避免短时切回前台无意义清掉 5 分钟高频扫描缓存；权限/设置变化仍可调用原 `invalidate()` 强刷。

5. `app/src/main/java/com/xlm/aperiolite/core/ToolOrchestrator.kt`
   - 新增 `isParallelSafeReadStep`、`groupParallelBatches`、`executePlanParallel`。
   - 仅对无相互依赖且 `risk == Risk.SAFE && !requiresConfirmation` 的只读/分析步骤并行执行；写操作、外部修改与需确认步骤仍严格串行。保留原 `executePlan` 接口不变。

6. `app/src/main/java/com/xlm/aperiolite/data/DataGuards.kt`
   - `historyForModel` 新增可选默认参数 `autoCompactDropped: Boolean = true`（向后兼容）。
   - 在没有显式前导且超额丢弃较早对话（≥2 条）时，本地零延迟自动生成精简摘要锚点（最初目标 + 近期被挤掉的要求/结论），避免静默丢光脉络。

7. `app/src/main/java/com/xlm/aperiolite/ui/MainActivity.kt`
   - `onResume()` 改为 `CapabilityScanner.invalidateIfOlderThan(60_000L)`。
   - `warmModel()` 改为 `Prewarm.warmAll(...)` 同时预热主模型与前 2 个备用模型 origin。
   - `streamChat` 首字放行阈值优化：非 `【` 标注开头且非疑似拒绝前缀时，无工具 6 字 / 带工具 12 字（或首段 20 字遇标点）立即放行，保留结束后的全量 `FakeToolCallGuard` / `RefusalGuard` 兜底。
   - `streamChat` 接入 `ModelRouter.recordFailure` / `recordSuccess`，流式中途中断且已输出内容时明确保留已输出文本并提示未重复请求备用模型。

## 说明
- 本环境无 Android SDK / Gradle 联网编译环境，未执行 `./gradlew` 实机编译；已完成全部 7 个文件的大括号/圆括号/方括号语法平衡校验与精确锚点比对。
