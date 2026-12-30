# AperioLite 补丁：修复 Android `tsnet Start failed: route ip+net: netlinkrib: permission denied`

## 根因
真机截图报错 `tsnet Start failed: tsnet: route ip+net: netlinkrib: permission denied`：
Android 11+ 的 SELinux 策略禁止普通应用 UID 打开 `NETLINK_ROUTE` socket，Go 标准库 `net.Interfaces()` 在 `tsnet.Start()` 内部的 `netmon` 阶段直接被内核拒绝（即使已引入 `tailscale.com/feature/androidbin`）。

## 修复（仅 2 个代码文件）
1. **新增 `tsnet_bridge/interfaces_android.go`**（`//go:build android`）：
   - 在 `init()` 中调用官方钩子 `netmon.RegisterInterfaceGetter(androidSafeInterfaces)`。
   - 导出 `SetInterfaces(rawJSON string)` 接收 Java 侧网卡快照并写入 `netmon.Interface.AltAddrs`（彻底跳过 `NETLINK_ROUTE`）。
   - 未收到快照前返回最小回环 `lo` 兜底，绝不再调 `net.Interfaces()`。
2. **修改 `app/src/main/java/com/xlm/aperiolite/tools/ApTsnetBackend.kt`**：
   - 在调用 `Start(...)` 前，通过 Android 允许的 `java.net.NetworkInterface.getNetworkInterfaces()` 采集网卡与地址快照（含 IPv4/IPv6 CIDR、MTU、Flags），反射调用 `SetInterfaces(String)` 传给 Go。

## 应用与验证
1. 解压覆盖到 `AperioLite/` 仓库根目录。
2. 推送到 `main`，等待 GitHub Actions 自动重编 `app/libs/ap_tsnet.aar` 并发布新 APK。
3. 真机打开 **AP MCP 服务** 开关：不再出现 `netlinkrib: permission denied`，应正常进入 **需登录（弹出 Tailscale 授权链接）** 或 **已连接（自动回填 `https://xxx.ts.net/mcp`）**。
