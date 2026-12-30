# AperioLite 整合增量补丁包（v2）：Muse MCP 直连令牌 + AP 独立 MCP 服务 + 安全加固

基于仓库 `lxm5440-ai/AperioLite`（`main` 提交 `2f3d311` 之后，已含 `MuseMcpTokenStore.kt`）生成。
本包已**完整包含上一版全部改动及本次优化**，直接覆盖解压即可，无需叠加两个压缩包。共 **14 个文件**（13 个源码/测试 + 本说明）。

## 一、本次新增优化（相对 v1）
1. **严格收敛 Muse 入口（`AssistPanel.kt`）**：两处工具清单由 `filterMuseForRequest(...)` 改为 `withoutMuse(...)`，确保**仅主聊天**明确委派时可调用 Muse；助手面板、悬浮光点、工作流全部隔离。
2. **公网连通性一键检测（`AgentVScreenCard.kt` + `MuseMcpTunnel.kt`）**：设备空间卡片新增「检测连通性」按钮，并行检测 `127.0.0.1:18790/health` 与公网 HTTPS `/health`；探测强制关闭重定向（`followRedirects(false)` / `followSslRedirects(false)`），防止 HTTPS→HTTP 或内网重定向误报通过。
3. **服务端安全加固（`MuseMcpServer.kt`）**：
   - 鉴权失败限流（60 秒内 15 次无效令牌返回 `429 Too Many Requests` + `Retry-After: 60`）。
   - 工具返回值自动脱敏：若输出意外包含当前 Bearer Token，自动替换为 `[REDACTED]`。
   - HTTP 协议健壮性：拒绝 `Transfer-Encoding: chunked`（`400`）与缺少 `Content-Length` 的 POST（`411`）；`405` 附带 `Allow: POST`；拒绝 JSON-RPC batch 数组请求（`-32600`）；`/health` 支持 `HEAD`。
4. **单测扩展（`MuseMcpServerTest.kt`）**：新增鉴权失败限流窗口与令牌脱敏单测。

## 二、包含文件清单

### 新增（4 个）
1. `app/src/main/java/com/xlm/aperiolite/tools/MuseMcpTunnel.kt`
2. `app/src/main/java/com/xlm/aperiolite/tools/MuseMcpServer.kt`
3. `app/src/main/java/com/xlm/aperiolite/core/MuseMcpService.kt`
4. `app/src/test/java/com/xlm/aperiolite/MuseMcpServerTest.kt`

### 修改（9 个）
5. `app/src/main/java/com/xlm/aperiolite/tools/MuseMcpTokenStore.kt`
6. `app/src/main/java/com/xlm/aperiolite/tools/MuseMcpOAuth.kt`（已停用兼容桩，确认无外部引用后可 `git rm`）
7. `app/src/main/java/com/xlm/aperiolite/tools/OAuthRedirectActivity.kt`（移除 `/mcp`，保留 Gmail/Outlook）
8. `app/src/main/AndroidManifest.xml`（移除 `/mcp` intent-filter，注册 `MuseMcpService`）
9. `app/src/main/java/com/xlm/aperiolite/tools/McpManager.kt`（移除 Muse OAuth 续期钩子）
10. `app/src/main/java/com/xlm/aperiolite/tools/McpDynamicTools.kt`（切换至 `MuseMcpTokenStore.SERVER_NAME`）
11. `app/src/main/java/com/xlm/aperiolite/core/ApCommand.kt`（新增 `enqueueExternalConfirm` 与结果回调）
12. `app/src/main/java/com/xlm/aperiolite/ui/AgentVScreenCard.kt`（直连令牌管理卡 + 连通性检测按钮）
13. `app/src/main/java/com/xlm/aperiolite/ui/AssistPanel.kt`（改为 `withoutMuse` 严格隔离）

## 三、联动与边界说明
- **PC 端无需改动**：已核查 `pc/ap2_mcp.py` 与 `pc/ap2_transport.py`，无 Muse OAuth 依赖，`8765` 端口与设备互联不受影响。
- **旧中转工具类保留**：`MuseRelay.kt` 与 `pc/ap2_pc.py:535` 仍被 `PcRelay.kt` / `DeviceLink.kt` / `NodeServer.kt` 复用加解密与合并逻辑，不要直接删除。
- **Tailscale Funnel**：Android 官方 Tailscale 客户端不开放 `tailscale funnel` CLI，需在具备 CLI 的环境（如 Termux/宿主）执行 `tailscale funnel --https=443 http://127.0.0.1:18790` 后把 HTTPS 地址填入设备空间并点「检测连通性」。

## 四、应用与验证
1. 解压覆盖到 `AperioLite/` 仓库根目录（如已解压过 v1，直接覆盖即可）。
2. （可选）确认无外部引用后删除停用桩：`git rm app/src/main/java/com/xlm/aperiolite/tools/MuseMcpOAuth.kt`
3. 在具备 Android SDK / Gradle 的环境执行：
   - `./gradlew testDebugUnitTest --tests com.xlm.aperiolite.MuseMcpServerTest --tests com.xlm.aperiolite.McpDynamicToolsTest`
   - `./gradlew assembleDebug`
