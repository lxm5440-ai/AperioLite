# AperioLite 补全交付说明

基准包：`AP最新代码.zip`（`AperioLite-main`，版本 `0.57.13` / `versionCode = 280`）

## 一、新增与修改文件清单

### 新增源码文件（9 个）
- `app/src/main/java/com/xlm/aperiolite/tools/McpManager.kt`：MCP 安全管理门面（新增、编辑、删除、启停、真实连接测试、自动发现工具、URL HTTPS 校验、令牌加密存储、元数据记录；UI 不直接访问 `Ap1State` / `SecretStore`）。
- `app/src/main/java/com/xlm/aperiolite/tools/MailConnectors.kt`：Gmail（Google OAuth 2.0）与 Outlook（Microsoft Entra / Graph）连接器，包含 PKCE 生成、授权 URL 构建、授权码换 Token、Keystore 加密存储、诚实状态机（不伪造连接成功）、只读邮件查询与读取、确认门控发送接口。
- `app/src/main/java/com/xlm/aperiolite/core/ConnectorRegistry.kt`：统一连接器注册表，汇总 GitHub、MCP、Gmail、Outlook 状态快照。
- `app/src/main/java/com/xlm/aperiolite/core/ToolOrchestrator.kt`：P2 工具调度与任务编排器（意图识别 → 候选工具评分排序 → 任务规划 → 权限确认 → 防循环 → 超时/有限重试/取消/回退 → 结果验证 → `SelfEvolutionEngine` 学习反馈）。
- `app/src/main/java/com/xlm/aperiolite/data/MemoryEngine.kt`：P3 长期记忆引擎（规范化与相似度去重、同键冲突检测与取代链、显式纠错、关键词+主题+时间衰减+重要度混合检索）。
- `app/src/main/java/com/xlm/aperiolite/core/WorkflowEngine.kt`：P3 自定义 Agent 与自动化工作流引擎（CRUD、JSON 序列化、模板变量编译、复用 `ToolOrchestrator` 执行）。
- `app/src/main/java/com/xlm/aperiolite/sync/SyncEnvelope.kt`：P3 跨设备同步增量信封与 LWW 冲突合并器（Tombstone 支持，自动剥离设备绑定敏感键）。
- `app/src/main/java/com/xlm/aperiolite/ui/UiInteractionGuard.kt`：P0 界面交互辅助（选区清除信号、轻量菜单 vs 保护性弹窗关闭策略、窄屏 `< 360dp` 顶部栏布局规格）。
- `app/src/main/java/com/xlm/aperiolite/ui/AccountConnectorCenter.kt`：P1 简约轻量风格「账号与连接器」管理中心界面（细线分隔、透明背景、紧凑列表；接入 GitHub、MCP、Gmail/Outlook 全部真实逻辑与保护性确认弹窗）。

### 修改既有文件（4 个，最小化手术式修改）
- `app/src/main/java/com/xlm/aperiolite/tools/GithubConnector.kt`：保留全部既有查询/创建 Issue 方法，新增 `ConnectionStatus`、`updateCredential`、`disconnect`、`verifyConnection`（真实调用 `/user`）、`checkPermissions`。
- `app/src/main/java/com/xlm/aperiolite/tools/Ap1PackTools.kt`：仅将 `private object McpClient` 调整为 `internal object McpClient`，由 `McpManager` 统一复用，零重复逻辑。
- `app/src/main/java/com/xlm/aperiolite/core/SelfEvolutionEngine.kt`：向后兼容增加 `latencyMs` 统计、`avgLatencyMs` 字段与 `recommendedScore(toolName)` 接口。
- `app/src/main/java/com/xlm/aperiolite/ui/SettingsMidScreen.kt`：`settingsAccount` 分区切换为调用 `AccountConnectorCenter(...)`，保留既有备份与设置逻辑。
- `app/src/main/java/com/xlm/aperiolite/ui/MainActivity.kt`：为聊天消息气泡增加点击空白清除文本选区与焦点（`key(bubbleSelTick)` + `clearFocus`），并在顶部栏通话按钮接入 `UiInteractionGuard.topBarSpec(...)` 窄屏适配。

### 新增单元测试文件（6 个）
- `app/src/test/java/com/xlm/aperiolite/McpManagerTest.kt`
- `app/src/test/java/com/xlm/aperiolite/MailConnectorsTest.kt`
- `app/src/test/java/com/xlm/aperiolite/ToolOrchestratorTest.kt`
- `app/src/test/java/com/xlm/aperiolite/MemoryEngineTest.kt`
- `app/src/test/java/com/xlm/aperiolite/WorkflowAndSyncTest.kt`
- `app/src/test/java/com/xlm/aperiolite/UiInteractionGuardTest.kt`

## 二、校验结果说明
- **括号/分隔符与文件完整性静态检查**：19 个新增/修改 Kotlin 文件全部通过。
- **`tools/check_stability.py`**：本批次新增及修改文件 **0 项新增违规**（已将 `ToolOrchestrator` 中的线程创建改为复用 `AppExecutors.newSerial("tool-orch")`）。注：原基准包本身存在 `CrashLog.kt`、`ScreenShareService.kt`、`DeviceLink.kt`、`AccessServices.kt`、`BuiltinPacksDaily.kt`、`BuiltinPacksSystem.kt`、`WakeService.kt` 等既有门禁提示，本批次未改动这些文件。
- **Gradle 单元测试 / Android Lint / UI 测试 / APK 构建**：当前离线沙箱仅安装 JDK 17，未安装 Android SDK、Gradle Wrapper 缓存及 Kotlin 编译器，且禁止外网下载依赖，因此未在此环境直接执行 `./gradlew testDebugUnitTest`、`./gradlew lint` 或 `assembleDebug`。请在本地或 GitHub Actions CI 中执行上述构建与测试。

## 三、外部配置待办（非代码缺陷）
1. **Gmail OAuth**：需在 Google Cloud Console 创建 OAuth 2.0 客户端，启用 Gmail API，配置 Redirect URI `com.xlm.aperiolite://oauth2redirect/gmail`，并在 App「账号与连接器 → Gmail → 接入配置」填入 Client ID。
2. **Outlook OAuth**：需在 Microsoft Entra 注册应用，授予 `Mail.Read`（及需要发信时的 `Mail.Send`），配置 Redirect URI `com.xlm.aperiolite://oauth2redirect/outlook`，并在 App 内填入 Client ID 与 Tenant ID。
3. **OAuth 回调 Activity Intent Filter**：如需一键从浏览器回跳自动完成 `exchangeAuthorizationCode`，请在 `AndroidManifest.xml` 为承接回调的 Activity 绑定 `com.xlm.aperiolite://oauth2redirect/*`。
