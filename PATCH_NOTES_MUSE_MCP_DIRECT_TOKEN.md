# AperioLite 增量补丁说明：Muse MCP 直连令牌 + AP 独立 MCP 服务

基于仓库 `lxm5440-ai/AperioLite`（`main` 提交 `2f3d311` 之后，已含 `MuseMcpTokenStore.kt`）生成。
仅包含**新增 / 修改的 12 个文件 + 本说明**，不是完整工程包。

## 一、包含文件清单

### 新增（4 个）
1. `app/src/main/java/com/xlm/aperiolite/tools/MuseMcpTunnel.kt`
   - Tailscale Funnel / HTTPS 公网入口校验与命令生成。
   - 强制要求 `https://`、拒绝私网/本机 IP、**禁止暴露 `NodeServer.PORT (8765)`**。
   - 生成唯一转发命令：`tailscale funnel --https=443 http://127.0.0.1:18790`。
2. `app/src/main/java/com/xlm/aperiolite/tools/MuseMcpServer.kt`
   - 独立 HTTP/1.1 JSON-RPC 2.0 MCP Server，仅绑定 `127.0.0.1:18790`（不碰 `8765`）。
   - 支持 `initialize`、`notifications/initialized`、`ping`、`tools/list`、`tools/call`（及 `ap_confirm_status` 确认单状态查询）。
   - 每次 `/mcp` 请求都通过 `MuseMcpTokenStore.authenticate` 做常量时间 Bearer Token 校验；关闭或重置令牌后旧令牌立即返回 `401`。
   - 安全边界：`Risk.BLOCK` 永不暴露/执行；任何支付、购买、删文件、危险或写操作（`Risk.CONFIRM`、`paymentConfirmNeeded` 或高危关键词）均**不会直接远程执行**，而是进入 AP 本机原生确认流程（`ApCommand.enqueueExternalConfirm`）。
   - 防止递归暴露 `Muse任务代理` 工具。
3. `app/src/main/java/com/xlm/aperiolite/core/MuseMcpService.kt`
   - 承载 `MuseMcpServer` 的前台服务（`START_NOT_STICKY`，通知栏带停止按钮），与 `NodeService` 完全隔离。
   - 服务关闭 / 划掉任务 / 销毁 / 撤销令牌时自动停止监听。
4. `app/src/test/java/com/xlm/aperiolite/MuseMcpServerTest.kt`
   - Bearer 解析、Funnel HTTPS/8765 校验、危险/写操作确认门控单测。

### 修改（8 个）
5. `app/src/main/java/com/xlm/aperiolite/tools/MuseMcpTokenStore.kt`
   - 增加 `SERVER_NAME = "Muse任务代理"`、`DEFAULT_PORT = 18790`。
   - `setEnabled` 改为 `Store.editSync` 同步落盘，确保关闭后正在到达的请求立刻失效。
6. `app/src/main/java/com/xlm/aperiolite/tools/MuseMcpOAuth.kt`
   - 替换为**已停用兼容桩**（移除全部浏览器授权、OAuth 2.0、PKCE、回调和令牌交换逻辑，仅保留 `SERVER_NAME` 别名以防外部旧引用报错；合并确认无旧引用后可直接 `git rm`）。
7. `app/src/main/java/com/xlm/aperiolite/tools/OAuthRedirectActivity.kt`
   - 移除 `/mcp` Muse OAuth 回调分支；**完整保留 `/gmail` 与 `/outlook` OAuth**。
8. `app/src/main/AndroidManifest.xml`
   - 移除 `OAuthRedirectActivity` 的 `/mcp` `<intent-filter>`（保留 `/gmail` 与 `/outlook`）。
   - 注册 `<service android:name=".core.MuseMcpService" android:exported="false" android:foregroundServiceType="dataSync"/>`。
9. `app/src/main/java/com/xlm/aperiolite/tools/McpManager.kt`
   - 移除 `MuseMcpOAuth.refreshIfNeeded(ctx)` 调用；**保留全部通用 MCP Client、动态发现、动态调用及错误校验逻辑**。
10. `app/src/main/java/com/xlm/aperiolite/tools/McpDynamicTools.kt`
    - `MuseMcpOAuth.SERVER_NAME` 切换为 `MuseMcpTokenStore.SERVER_NAME`。
    - 保留主聊天显式委派过滤（`filterMuseForRequest`）及光点/工作流隔离（`withoutMuse`）。
11. `app/src/main/java/com/xlm/aperiolite/core/ApCommand.kt`
    - 新增 `enqueueExternalConfirm(ctx, taskId, tool, text)` 与 `onExternalConfirmResolved` 回调，复用 AP 现有通知 + 弹窗 + TTL 确认机制。
12. `app/src/main/java/com/xlm/aperiolite/ui/AgentVScreenCard.kt`
    - 将 `MuseMcpCard()` 替换为直连令牌管理卡片：服务开关（默认关）、运行状态角标、公网 HTTPS 地址保存与复制、Bearer Token 掩码显示/显隐/复制、重置令牌、关闭并撤销、Tailscale Funnel 隧道命令复制。

## 二、覆盖与未受影响项核查

- **PC 端联动检查**：已核查 `pc/ap2_mcp.py`（纯通用 STDIO + HTTP JSON-RPC 2.0 MCP Client，无 Muse OAuth 依赖）及 `pc/ap2_transport.py`（仅服务回环/私网/Tailscale CGNAT `100.64/10`），**PC 端无需改动**，现有手机-电脑设备互联与 `8765` 端口不受影响。
- **原有 MCP 保护**：`McpClient`、`McpManager`、`McpDynamicTools`、`McpStdio`、`McpStdioTool`、Gmail/Outlook/GitHub/Agent-VScreen 全部保留。
- **Android 平台说明**：Android 官方 Tailscale 客户端不向第三方 App 开放 `tailscale funnel` CLI。本补丁已完成 `MuseMcpTunnel` 配置、HTTPS/8765 校验、一键复制转发命令及本地 `/health` 探测；实际公网 HTTPS 隧道需在具备 Tailscale CLI 的环境（如 Termux 或随行宿主）执行 `tailscale funnel --https=443 http://127.0.0.1:18790` 并填入返回的 `https://<node>.ts.net` 地址。

## 三、应用与验证

1. 将本压缩包解压覆盖到仓库根目录 `AperioLite/`。
2. （可选）确认无外部引用后删除已停用桩文件：`git rm app/src/main/java/com/xlm/aperiolite/tools/MuseMcpOAuth.kt`
3. 在具备 Android SDK / Gradle 的机器上运行：
   - `./gradlew testDebugUnitTest --tests com.xlm.aperiolite.MuseMcpServerTest --tests com.xlm.aperiolite.McpDynamicToolsTest`
   - `./gradlew assembleDebug`
4. 真机验收：
   - 设备空间开启「AP MCP 服务」→ 检查状态显示 `127.0.0.1:18790` → 配置 Tailscale Funnel HTTPS 地址。
   - 不带 Token 或用旧 Token 请求 `POST /mcp` → 应返回 `401`。
   - 重置令牌 → 旧 Token 立即返回 `401`，新 Token 正常 `initialize` / `tools/list`。
   - 调用 `Risk.CONFIRM` 或含付款/删除关键词的工具 → 应返回 `pending_confirmation` 并在手机端弹出 AP 本机确认通知/弹窗。
   - 关闭开关或「关闭并撤销」→ 服务停止，公网入口不可访问。
