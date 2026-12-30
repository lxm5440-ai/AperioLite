# AperioLite 内置 Tailscale (`tsnet`) 桥接契约与真机验收

本文件说明如何在具备 Go / `gomobile` / Android SDK 的构建环境中，为 `MuseMcpTsnetBridge` 接入真实的嵌入式 Tailscale Funnel 节点，并完成发版与真机验收。

## 1. 桥接接口（已内置于 Kotlin 源码）

在 `com.xlm.aperiolite.tools.MuseMcpTsnetBridge` 中注册 `Backend` 实现即可：

```kotlin
MuseMcpTsnetBridge.registerBackend(object : MuseMcpTsnetBridge.Backend {
    override fun start(
        localPort: Int,      // 固定为 18790（绝不是 NodeServer 8765）
        hostname: String,    // 默认 "aperio-mcp"
        stateDir: File       // context.noBackupFilesDir/ap_muse_tsnet
    ): MuseMcpTsnetBridge.Backend.StartResult {
        // 1. 以 tsnet.Server{Hostname: hostname, Dir: stateDir.absolutePath} 启动
        // 2. 使用 s.ListenFunnel("tcp", ":443") 反向代理到 http://127.0.0.1:$localPort
        // 3. 若需要登录，返回 StartResult(ok = false, authUrl = loginURL)
        // 4. 成功返回 StartResult(ok = true, publicBaseUrl = "https://<node>.ts.net")
        // 5. 失败返回 StartResult(ok = false, error = "具体原因")
    }

    override fun stop() {
        // 立即关闭 Funnel listener 与 tsnet.Server，使公网 HTTPS 地址失效
    }
})
```

## 2. 安全硬边界
- **只允许转发 `127.0.0.1:18790`**，禁止将 `NodeServer` 的 `8765` 端口接入 Funnel。
- `stateDir` 必须位于 `noBackupFilesDir` 下，避免设备身份私钥被系统备份导出。
- 失败绝不假报「已连接」：`MuseMcpTsnetBridge` 仅在收到有效公网 `https://` 地址时进入 `CONNECTED`；失败按 `2s → 4s → 8s → 16s → 30s` 自动重试最多 5 次；关闭开关立即取消重试并调用 `stop()`。

## 3. 版本与构建命令
- 补丁目标版本号：`0.57.111`（`versionCode = 378`）
- 单测：`./gradlew testDebugUnitTest --tests com.xlm.aperiolite.MuseMcpServerTest --tests com.xlm.aperiolite.McpDynamicToolsTest`
- 构建：`./gradlew assembleDebug`（或带签名的 `assembleRelease`）

## 4. 真机验收步骤
1. 打开 AperioLite → **设备空间** → **AP MCP 服务（Muse 直连令牌）**，确认默认状态为**已关闭**且不影响悬浮光点和普通聊天。
2. **开开关**：打开开关 → 本地 `127.0.0.1:18790` 启动，同时触发 `MuseMcpTsnetBridge.start`（若未内置 `tsnet` `.aar`，界面如实提示失败原因，不假报已连接；若已内置并首次需登录，点击「打开授权链接」完成 Tailscale 登录）。
3. **复制地址与令牌**：点「复制地址」（`https://<node>.ts.net/mcp`）与「复制令牌」（256 位随机 Bearer Token）。
4. **外面填入能连上**：在外部机器/客户端（非同一局域网）向 `POST https://<node>.ts.net/mcp` 发送带 `Authorization: Bearer <token>` 的 `initialize` 与 `tools/list`，确认返回 `200`；不带令牌或换旧令牌确认返回 `401`。
5. **重置令牌**：点「重置令牌」，确认旧令牌立即 `401`、新令牌可用。
6. **关开关连不上**：关闭开关（或点「关闭并撤销」），再次从外部请求 `https://<node>.ts.net/mcp`，确认立即无法连接。
7. **同类连接核查**：同时检查副屏 `Agent-VScreen`（探测在线且工具同步成功才显示「运行中」）、电脑端与局域网其他 AP 设备互联（`8765`）正常。
