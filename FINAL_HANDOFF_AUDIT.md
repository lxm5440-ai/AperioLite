# AperioLite 最终增量补充与审计交接说明（无重复文件）

本包仅包含**此前 `AperioLite-UI-Final-Patch.zip` 之后新增/修改、未重复打包**的 2 个文件，可直接覆盖到基线 `0f6fb248`（或叠加在 `AperioLite-UI-Final-Patch.zip` 之上）。

## 一、本包包含文件
1. `app/src/main/java/com/xlm/aperiolite/tools/MailConnectors.kt`
   - 新增 `@Synchronized fun refreshAccessToken(ctx, provider)`：使用 `SecretStore` 加密保存的 `refreshTokenEnc` 向 OAuth 令牌端点发起真实 `grant_type=refresh_token` POST 请求，校验 `HostGuard.requireHttpsForKey` 后加密回写新令牌。
   - 更新 `readValidAccessToken`：遇 `HealthState.EXPIRED` 时自动触发 `refreshAccessToken` 刷新，失败则诚实返回 `null`（绝不伪造连接成功）。
   - 更新 `exchangeAuthorizationCode`：在 POST 授权码前新增 `HostGuard.isHttpsUrl(endpoint)` 校验。
   - 保留此前已改好的 `sendGmailMessage` 清洗后 `$recipient` 返回文本与全部 CRLF 过滤 / `HostGuard` 校验。
   - 已校验括号配对一致（大括号 `175/175`，圆括号 `560/560`）。
2. `FINAL_HANDOFF_AUDIT.md`（本说明文件）

## 二、补充核对与勘误
- **`SharedHttp.kt` 重定向安全（勘误）**：此前审计时误判其未做重定向保护；精读 `SharedHttp.kt:23-65` 后确认已内置 `SENSITIVE_HEADERS`、`redirectLeavesOrigin` 与 `tagOrigin` 拦截器（跨源/降级时 GET/HEAD 自动摘除全部敏感头，带正文请求直接拒绝跟随）。因此本轮**未重复修改** `SharedHttp.kt`。
- **`AICore.kt` vs `AiCore.kt`**：互补分层，非重复实现。
- **`McpClient` 可见性**：定义于 `Ap1PackTools.kt:1513`，为 `internal object McpClient`，同模块 `McpManager.kt` 可直接调用。
- **`AgentLoopController.kt`**：已使用 `LinkedHashSet<String>` 检测 A-B-A 震荡循环。

## 三、七大扩展方向已有模块索引（避免审查时重复开发）
1. 多模型智能路由：`AICore.kt`、`AiCore.kt`、`ModelCapabilityProbe.kt`、`ModelShortlist.kt`、`RoutePriority.kt`、`DirectRouter.kt`
2. 回答质量评估：`AgentSupervisor.kt`、`FollowUpLogic.kt`、`TaskLearning.kt`
3. 统一任务调度：`TaskFlow.kt`、`TaskRecovery.kt`、`TaskLog.kt`、`GoalMode.kt`、`AutoBackupWorker.kt`
4. 文件与知识引擎：`FileTextExtractor.kt`、`LargeFile.kt`、`FileOfficeTools.kt`、`BuiltinFileOps.kt`、`WorkspaceFiles.kt`（已依赖 ML Kit 中文 OCR）
5. 多设备实时协同：`DeviceLink.kt`、`PcProtocol.kt`、`PcRelay.kt`、`MuseRelay.kt`、`RelayClient.kt`、`RelayAccel.kt`、`RelayWake.kt`
6. 运行监控与诊断：`HealthProbe.kt`、`AppLog.kt`、`CrashLog.kt`、`TaskLog.kt`、`OutboundSecurityGuard.kt`、`MainCardsExports.kt`（`exportCrashLog`）
7. 开放生态扩展：`PluginRegistry.kt`、`CodePlugins.kt`、`BuiltinPlugins.kt`、`PluginFileIo.kt`、`McpManager.kt`、`McpStdio.kt`、`McpStdioTool.kt`、`SkillGithubInstall.kt`

## 四、待本地 Android Studio / CI 完成项
- 沙盒无 Android SDK / Gradle / 外网，未执行 `:app:testDebugUnitTest`、Lint 或 APK 编译。
- Gmail / Outlook 真实 OAuth 登录需外部配置 `Client ID` 与 `Redirect URI`。
