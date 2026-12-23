# AP2 v0.53.182（versionCode 257）三方合入与唤醒/对话优化

> 基于 **Muse `v0.53.181`** 底座，合入 **克劳德复核补丁（改进版）**、**`MainActivity` 工程收口与干净打包**，并针对真机痛点做了 **唤醒灵敏度 + 连续会话防卡断** 优化。

## 改动清单

### 1. 合入克劳德 `ApCommand.kt` 游标兜底（改进版）
- `core/ApCommand.kt`：唤醒长连接带 `?since=` 遇非 2xx 时，在 `4xx`（排除 `429` 限流）或 `failStreak >= 2`（连续重试仍失败）时清零 `lastEventId`，下一轮不带 `since` 重订。既避免坏游标死循环，又避免单次 `5xx`/`429` 瞬时抖动误丢缓存消息。

### 2. 收口 Muse 遗留 `MainActivity.kt` 3 处 + 测试锁
- 内嵌 `WebView(ctx)` 迁至 `SafeWebView.create(ctx, SafeWebView.Profile.BROWSER)`，删 4 行冗余 `settings.*`，补齐 `allowContentAccess = false`、`allowFileAccessFromFileURLs = false`、`allowUniversalAccessFromFileURLs = false`、`safeBrowsingEnabled = true`、`MIXED_CONTENT_COMPATIBILITY_MODE`。
- 两处后台轮询裸 `Thread` 迁至 `AppExecutors.newDaemonThread("ap-relay-poll")` / `"ap-peer-chat-poll"`。
- `SlimCloseoutTest.kt` 移除 `MainActivity.kt` 豁免，全仓 `src/main` 0 违规。

### 3. 语音唤醒灵敏度调优（模型阈值与关键词文件同步）
- `voice/OfflineWake.kt`：`thresholdFor` 从 `0.40 / 0.30 / 0.20` 调优为 `0.36 / 0.25 / 0.16`（中档对齐 sherpa-onnx 官方默认 `0.25`），保持单字「小欧」`+0.15f` 防误触间距。
- 同步更新 `app/src/main/assets/wake-kws/` 下 4 份关键词文件（`keywords-low.txt`、`keywords-mid.txt`、`keywords-high.txt`、`keywords.txt`），与 `OfflineWakeTest.kt` 断言完全对齐。

### 4. 修复连续唤醒会话偶发卡断（“只能说一句就结束”）
- `ui/MainActivity.kt`：`LaunchedEffect(busy, wakeSession)` 补齐 `pending` 与 `voiceListening` 依赖键。当回复结束时若仍有待确认项或识别状态未落下，状态变化后能重新触发续听，不再静默停住。

### 5. 干净打包与版本递增
- `app/build.gradle.kts`：`versionCode` `256 → 257`，`versionName` `0.53.181 → 0.53.182`（`update.json` 仍保持 244，按攒批未发规矩）。
- 新增 `tools/make_clean_zip.py`，新包彻底剔除 `local.properties`、`pc/ap2-memory.json`（个人记忆）及所有 `__pycache__/`、`*.pyc`，保留 `pc/clash-core/mihomo-windows-amd64.zip` 离线核心。

## 验证结果
- `python3 tools/check_stability.py`：通过
- `python3 tools/check_pc_protocol.py`：通过（500 项检查）
- `python3 tools/check_package_clean.py`：通过
- `python3 -m unittest discover -s pc -p "test_*.py"`：95/95 通过
- `SlimCloseoutTest` 同口径源码扫描：0 违规
- 关键词文件与 `OfflineWake.thresholdFor` / `singleThresholdFor` 一致性核验：4/4 全部一致
- 注：当前环境无 `gradle` / `kotlinc`，未做 Android 编译与 Gradle 单测；构建安装后请重点验收：
  1. 唤醒词中/高档触发灵敏度与防误触；
  2. 唤醒后连续多轮对话是否不再一句话就断；
  3. 「搞鸡毛」等吐槽自然接话（`v0.53.181` 已有修复，装新包即生效）；
  4. 发图修图请在模型设置里绑定多模态看图模型（纯文本 `Qwen4-35B-A3B` 无法看图）。
