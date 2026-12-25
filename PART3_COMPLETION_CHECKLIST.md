# AperioLite 第三部分完成清单与交付说明

本交付包为**完整项目 ZIP**（已合并：现有 `AperioLite-main` 基线源码 + 第二部分全部 12 个文件 + 第三部分全部 10 个新文件，不删除、不覆盖第一与第二部分任何核心实现）。

## 既有代码盘点（复用不重复造轮子）

- 跨设备协同：现有 `core/DeviceLink.kt`、`core/LanAuth.kt`、`core/PcProtocol.kt`、`core/PcRelay.kt`、`sync/ChatSync.kt`、`sync/SyncEnvelope.kt`、`core/RelayClient.kt`
- 自动化与定时：现有 `core/WorkflowEngine.kt`、`tools/WorkflowTools.kt`、`tools/ReminderTools.kt`、`backup/AutoBackupWorker.kt`
- 语音交互：现有 `voice/Voice.kt`、`voice/CallBargeIn.kt`、`voice/CallKeepAliveService.kt`、`voice/CustomVoiceClient.kt`、`voice/MicOwnerStateMachine.kt`、`device/BluetoothHub.kt`
- Android 系统能力：现有 `ui/FilePickers.kt`、`tools/Ap1DeviceTools.kt`、`tools/WorkspaceFiles.kt`、`tools/BuiltinFileOps.kt`
- 外部连接器：现有 `tools/MailConnectors.kt`、`tools/GithubConnector.kt`、`bot/BotWebhookBridge.kt`、`core/ConnectorRegistry.kt`、`ui/AccountConnectorCenter.kt`
- 权限与安全：现有 `core/PermissionBoundary.kt`、`core/PermissionGuard.kt`、`data/SecretStore.kt`、`data/HostGuard.kt`、`core/OutboundSecurityGuard.kt`
- 任务与通知：现有 `core/TaskLog.kt`、`data/StoreTaskLog.kt`、`ui/FloatingTaskNotification.kt`、`voice/WakeNotices.kt`

## 第三部分新增文件（`com.xlm.aperiolite.part3.*`）

### 生产代码（7 个模块，按指定开发顺序）
1. `app/src/main/java/com/xlm/aperiolite/part3/crossdevice/CrossDeviceHub.kt` — HMAC-SHA256 二维码配对（含过期与 nonce 防重放）、AES-256-GCM 加密信封、SHA-256 文件分片清单、指数退避重连、远程撤销授权与原子持久化。
2. `app/src/main/java/com/xlm/aperiolite/part3/automation/AutomationScheduler.kt` — `ONCE`/`DAILY`/`WEEKLY`/`MONTHLY`/`CONDITION` 规则调度（含月末日期夹紧与时区）、顺序多动作执行、暂停/恢复/取消、模板、失败通知、执行历史与重启漏跑任务发现。
3. `app/src/main/java/com/xlm/aperiolite/part3/capability/DeviceCapabilityHub.kt` — 13 类 Android 设备能力统一权限状态机、Android 10+ 剪贴板前台限制检查、下载文件名路径穿越与危险后缀拦截、分享载荷安全校验。
4. `app/src/main/java/com/xlm/aperiolite/part3/voice/VoiceSessionCoordinator.kt` — 语音交互状态机、barge-in 立刻停播切回聆听、连续对话轮次、音频焦点管理、蓝牙/有线耳机/扬声器/听筒路由优先级与断连自动回落、动画强度包络。
5. `app/src/main/java/com/xlm/aperiolite/part3/connectors/ExternalConnectorHub.kt` — 覆盖全部 10 类外部服务（Gmail / Outlook / Google Calendar / Microsoft Calendar / Google Drive / OneDrive / Dropbox / GitHub / Webhook / 通用 REST）、PKCE OAuth state 一次性校验、过期提醒、HTTPS/SSRF 拦截、CRLF 请求头清洗、Webhook HMAC-SHA256 验签。
6. `app/src/main/java/com/xlm/aperiolite/part3/security/PermissionSecurityCenter.kt` — 四级权限授权管理、敏感操作一次性二次确认令牌、自动脱敏操作审计日志、异常行为告警、AES-256-GCM `EncryptedSecretVault`。
7. `app/src/main/java/com/xlm/aperiolite/part3/notifications/TaskNotificationCenter.kt` — 后台任务四态分类（`RUNNING`/`COMPLETED`/`FAILED`/`CANCELLED`）、执行日志、失败重试入口、通知历史/未读管理、分类开关与跨午夜免打扰时段。

### 单元测试（3 套）
8. `app/src/test/java/com/xlm/aperiolite/part3/Part3CrossDeviceAndAutomationTest.kt`
9. `app/src/test/java/com/xlm/aperiolite/part3/Part3CapabilityAndVoiceTest.kt`
10. `app/src/test/java/com/xlm/aperiolite/part3/Part3ConnectorsSecurityNotificationTest.kt`

## 未完成项及原因（诚实说明）

- **离线环境限制**：当前执行环境无 Android SDK、Gradle 和 Kotlin 编译器，未实际运行 `./gradlew :app:testDebugUnitTest` 或 `:app:assembleDebug`；仅完成了全部新增 Kotlin 文件的括号/引号配对与 `emptyCatch`/裸 `Thread` 静态检查。
- **平台真机 UI / 系统服务绑定**：第三部分各模块已提供完整的状态机、安全逻辑与接口契约，实际 Android 系统权限弹窗、Compose 界面渲染、`NotificationListenerService` / `BluetoothManager` 硬件回调和各家云服务真实 OAuth App ClientID 绑定需在有 Android Studio / 真机与开发者凭据的环境中完成联调。

## 本地 / CI 验证命令

```bash
./gradlew :app:testDebugUnitTest \
  --tests "com.xlm.aperiolite.part3.Part3CrossDeviceAndAutomationTest" \
  --tests "com.xlm.aperiolite.part3.Part3CapabilityAndVoiceTest" \
  --tests "com.xlm.aperiolite.part3.Part3ConnectorsSecurityNotificationTest"
```
