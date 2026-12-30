# AperioLite 整合增量补丁包（v3）：Muse MCP 直连令牌 + 内置 `tsnet` 桥接 + 状态一致性校准

基于仓库 `lxm5440-ai/AperioLite`（`main` 提交 `2f3d311` 之后，已含 `MuseMcpTokenStore.kt`）生成。
本包已**完整包含 v1 + v2 + v3 全部改动**，直接覆盖解压即可。共 **17 个文件**（15 个源码/配置/测试 + 2 份说明文档），目标版本号 **`0.57.111`（`versionCode = 378`）**。

## 一、v3 新增改进（相对 v2）
1. **可插拔内置 Tailscale / `tsnet` 桥接层（`MuseMcpTsnetBridge.kt`）**：
   - 预留标准 `Backend` 接口（`start(localPort, hostname, stateDir)` / `stop()`），接入 gomobile/JNI `tsnet` `.aar` 后只需一行 `MuseMcpTsnetBridge.registerBackend(...)`。
   - 诚实状态机（绝不假报已连接）：`OFF` / `STARTING` / `AUTH_REQUIRED` / `CONNECTED` / `RETRYING` / `FAILED`。
   - 失败按 `2s → 4s → 8s → 16s → 30s` 指数退避自动重试（最多 5 次）；关闭开关立即取消重试并调用 `stop()` 撤销公网入口。
   - 接入 `MuseMcpService.kt` 启停生命周期，与 `NodeService` / `8765` 完全隔离。
2. **设备空间卡片与副屏状态诚实度修复（`AgentVScreenCard.kt`）**：
   - `MuseMcpCard()` 接入 `MuseMcpTsnetBridge` 实时状态监听（主线程更新 + `DisposableEffect` 释放监听），细分角标（已关闭 / 连接中 / 需登录 / 重试中 / 待验证 / 运行中 / 本地已开）；`AUTH_REQUIRED` 时显示「打开授权链接」与「复制登录链接」按钮。
   - **顺带修复副屏 `Agent-VScreen` 状态虚高**：原先仅 `probe.ok` 就置 `running = true`，现在改为 `probe.ok && (configured == null || discovery?.ok == true)`，工具同步失败时不再误显「运行中」。
3. **版本递增（`app/build.gradle.kts`）**：`versionCode` `377 → 378`，`versionName` `0.57.110 → 0.57.111`。
4. **单测扩展与契约文档**：
   - `MuseMcpServerTest.kt` 新增 `tsnet` 退避序列与 `stop()` 复位测试。
   - 新增 `docs/tsnet-bridge-contract.md`（Go/gomobile 接入契约 + 真机验收步骤）。

## 二、包含文件清单（17 个）
- 新增：`MuseMcpTunnel.kt`、`MuseMcpServer.kt`、`MuseMcpTsnetBridge.kt`、`MuseMcpService.kt`、`MuseMcpServerTest.kt`、`docs/tsnet-bridge-contract.md`
- 修改：`app/build.gradle.kts`、`AndroidManifest.xml`、`ApCommand.kt`、`McpDynamicTools.kt`、`McpManager.kt`、`MuseMcpOAuth.kt`（停用桩）、`MuseMcpTokenStore.kt`、`OAuthRedirectActivity.kt`、`AgentVScreenCard.kt`、`AssistPanel.kt`
- 说明：`PATCH_NOTES_MUSE_MCP_DIRECT_TOKEN.md`

## 三、诚实边界说明
- 本沙盒无 Android SDK / Gradle / Go 编译链，也无外网与 GitHub 推送权限，**未编译 APK、未推送或发 Release**。
- 当前包已完成 Kotlin 侧全部直连令牌服务、确认门控、隔离、状态机与 UI；要让手机端**不装外部 Tailscale App / Termux 也能自动生成 `https://xxx.ts.net/mcp`**，仍需在本地带 Go/`gomobile` 的构建环境按 `docs/tsnet-bridge-contract.md` 编入 `tsnet` `.aar` 并注册 `Backend`。
