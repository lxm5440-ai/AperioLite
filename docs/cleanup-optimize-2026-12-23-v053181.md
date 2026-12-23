# v0.53.181 瘦身收口与干净打包更新（2026-12-23）

> 在 `v0.53.181`（versionCode 256）基础上完成 `docs/slim-closeout-2026-12-23.md` 记录的 MainActivity 最后 3 处遗留收口，并修复打包泄漏问题。不改路由、闸门、话术或版本号；保留 Gemini 六块、协议契约及 `pc/clash-core/mihomo-windows-amd64.zip` 离线核心。

## 已完成改动

1. **MainActivity 内嵌 WebView 统一走 SafeWebView**
   - `app/src/main/java/com/xlm/aperiolite/ui/MainActivity.kt`：将最后 1 处裸 `WebView(ctx)` 改为 `SafeWebView.create(ctx, SafeWebView.Profile.BROWSER)`，移除被基线覆盖的 4 行冗余 `settings.*`（`javaScriptEnabled`、`allowFileAccess`、`domStorageEnabled`、`saveFormData`），补齐 `allowContentAccess = false`、`allowFileAccessFromFileURLs = false`、`allowUniversalAccessFromFileURLs = false`、`safeBrowsingEnabled = true`、`MIXED_CONTENT_COMPATIBILITY_MODE`。
2. **MainActivity 最后 2 处裸线程改走 AppExecutors.newDaemonThread**
   - 云端中转轮询线程：`AppExecutors.newDaemonThread("ap-relay-poll")`。
   - `peerChatPage` 定时刷新线程：`AppExecutors.newDaemonThread("ap-peer-chat-poll")`。
   - 统一命名、守护线程属性，并将未捕获异常记入 `AppLog`（不再静默丢失或无名裸跑）。
3. **收紧源码扫描单测锁**
   - `app/src/test/java/com/xlm/aperiolite/SlimCloseoutTest.kt`：移除 `MainActivity.kt` 对 `bareThread` 与 `WebView(` 的豁免，全仓 `src/main` 100% 强制执行（仅工厂类 `AppExecutors.kt` 与 `SafeWebView.kt` 允许原生构造）。
4. **新增一键干净打包脚本与剔除本机泄漏文件**
   - 新增 `tools/make_clean_zip.py`：复用 `tools/check_package_clean.py` 的规则自动排除本机文件与缓存，支持 `--keep-clash-core` 保留离线核心。
   - 本次新包已剔除原包中混入的 `local.properties`、`pc/ap2-memory.json`（本机记忆）及所有 `__pycache__/`、`*.pyc`。

## 校验结果

- `python3 tools/check_stability.py`：通过（存量未增、版本未漂移）。
- `python3 tools/check_pc_protocol.py`：通过（500 项检查，75 种 kind，确认类 14 种）。
- `python3 tools/check_package_clean.py`：通过。
- `python3 -m unittest discover -s pc -p "test_*.py"`：95/95 全部通过。
- 源码扫描复查：`src/main` 中除 `AppExecutors.kt` 与 `SafeWebView.kt` 外，裸 `Thread {` / `Thread(`、裸 `WebView(`、空 `catch` 均为 0。
- 注：当前离线环境无 `gradle` / `kotlinc`，未执行 Android APK 构建与 Gradle 单测；CI 或本机构建后建议重点回归内嵌网页打开/下载、云端中转轮询及设备会话页刷新。
