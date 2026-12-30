# AperioLite 补丁包（v4）：内置 `tsnet` Go 封装 + CI 自动编译 `ap_tsnet.aar` + `registerBackend` 接线

本包**直接叠加在已合并的 V3 之上**（仅包含 7 个新增/修改文件 + 本说明），把真正能生成 `https://xxx.ts.net/mcp` 的完整链路一次性接齐。

## 包含文件清单
1. **`tsnet_bridge/go.mod`** — Go 模块定义（依赖 `tailscale.com v1.78.1`）。
2. **`tsnet_bridge/bridge.go`** — 完整嵌入式 `tsnet` Funnel 反向代理：
   - 仅代理 `127.0.0.1:<localPort>`，硬拒绝 `8765`（`NodeServer`）。
   - 调用 `s.Up(ctx)`：需要登录时返回 `authUrl`，就绪后读取真实 `https://<dnsName>`。
   - 调用 `s.ListenFunnel("tcp", ":443")` 暴露公网 HTTPS 入口。
   - `Stop()` 立即关闭 HTTP proxy、Funnel listener 与 `tsnet.Server`，让公网地址即时失效。
3. **`tools/build_tsnet_aar.sh`** — 一键用 `gomobile bind -target=android/arm64 -androidapi=28` 编译 `app/libs/ap_tsnet.aar`。
4. **`.github/workflows/build.yml`** — 新增 Go 1.23 + `gomobile` 自动构建 `app/libs/ap_tsnet.aar` 步骤（并监听 `tsnet_bridge/**`、`tools/build_tsnet_aar.sh`），推送到 `main` 后 CI 自动把 `.aar` 编进 APK 并按原有流程升版发 Release。
5. **`app/src/main/java/com/xlm/aperiolite/tools/ApTsnetBackend.kt`** — 实现 `MuseMcpTsnetBridge.Backend`，调用 `tsnet_bridge.Tsnet_bridge.start/stop`。
6. **`app/src/main/java/com/xlm/aperiolite/core/ApApplication.kt`** — 主进程启动时自动调用 `MuseMcpTsnetBridge.registerBackend(ApTsnetBackend())`。
7. **`app/build.gradle.kts`** — 加入 `implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar"))))`，并递增版本号至 **`0.57.112`（`versionCode = 379`）**。

## 使用步骤（一次性）
1. 解压本包覆盖到已合并 V3 的 `AperioLite/` 仓库根目录。
2. 给脚本加执行权限（可选，CI 里已直接用 `bash tools/build_tsnet_aar.sh`）：`chmod +x tools/build_tsnet_aar.sh`。
3. 提交并推送到 `main` → GitHub Actions 自动执行：
   - 安装 Go 1.23 + `gomobile` → 编译 `app/libs/ap_tsnet.aar`
   - 跑协议检查、稳定性门禁、单测
   - 自动编译签名 APK 并发布 Release（若 CI 已有更高版本，沿用 `build.yml` 自动升版逻辑）
4. 真机验收：
   - 装上新包 → 设备空间 → **AP MCP 服务（Muse 直连令牌）** → 确认默认关闭、不挡光点。
   - **开开关**：首次按提示打开 Tailscale 登录链接完成授权 → 自动拿到 `https://<node>.ts.net/mcp`。
   - **复制地址和令牌** → 从非局域网外部客户端带 `Authorization: Bearer <token>` 请求 `POST /mcp` → 确认返回 `200`。
   - **重置令牌** → 旧令牌立即 `401`。
   - **关开关** → 外部再次请求立即连不上。

## 注意
- 本沙盒无 Go、`gomobile`、Android SDK/NDK 及外网权限，**无法在本机提前编好二进制 `.aar` / APK**；推送到仓库后由 GitHub Actions 自动编译并打进 APK。
- 首次在 Tailscale 账号启用 Funnel 时，需在 Tailscale 控制台 ACL 中允许 Funnel 与 MagicDNS/HTTPS Certificates。
