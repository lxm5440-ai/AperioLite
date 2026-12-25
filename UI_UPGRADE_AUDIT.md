# AperioLite 全局 UI 升级与基线核对报告

- **源码基线**：`0f6fb2480a12cb3241e118e3af56246b2560a62a`（`AperioLite-main (1).zip`）
- **交付方式**：完整 Android Studio 源码包（`AperioLite-UI-Refreshed-v2.zip`）

## 一、本轮已完成的修改文件清单

### 1. 全局设计系统与资源
- `app/src/main/java/com/xlm/aperiolite/ui/MainHelpers.kt`：升级全局色板（`Cream`/`SkyBg`/`Ink`/`SubInk`/`Accent`/`AccentLight`/`BusyAmber`/`Coral`/`PinkCard`）、`PinkNode`、`ChipColors` 与 `ChipGradients`。
- `app/src/main/java/com/xlm/aperiolite/ui/SettingsVisuals.kt`：统一圆角卡片规范（`16dp` 卡片、`24dp` 弹窗、`12dp` 控件）、细边框 `#E6ECF4`、浅分隔线 `#EEF1F6`、柔和底色 `#F1F4F9` 与成功/中性/危险/深色 CTA 状态色。
- `app/src/main/res/values/colors.xml`：更新 `ic_launcher_background` 为 `#EBF3FF`。
- `app/src/main/res/drawable/widget_bg.xml`：桌面小组件底板改为纯白 `#FFFFFF` + `#E6ECF4` 细边框。
- `app/src/main/res/drawable/widget_button_bg.xml`：小组件主按钮改为清爽蓝渐变（`#3B82F6` → `#2563EB`）。
- `app/src/main/res/drawable/widget_input_bg.xml`：小组件输入框改为浅冷灰 `#F1F4F9` + 细边框。
- `app/src/main/res/drawable/widget_shortcut_bg.xml`：小组件快捷卡改为 `#F6F8FC` + 细边框。

### 2. 核心 UI 组件与页面
- `app/src/main/java/com/xlm/aperiolite/ui/MainUiComponents.kt`：`NavBadge` 升级为 `34dp` 圆角方形（`10dp`）柔和浅底图标徽标；`DeviceStatusLine` 升级为成功/警告状态胶囊。
- `app/src/main/java/com/xlm/aperiolite/ui/MainCardsExports.kt`：`DeviceCard` 与 `SectionCard` 统一为纯白细边框卡片，移除旧版水彩渐变与装饰弧线。
- `app/src/main/java/com/xlm/aperiolite/ui/SidebarContent.kt`：侧边栏抽屉改为纯白底（兼容自定义壁纸与多主题）、蓝色渐变「新建窗口」按钮、无边框浅灰搜索框、浅蓝描边当前会话高亮卡、简洁底部设置入口。保留所有 `remember(...)` 与 `contentType` 性能优化约束。
- `app/src/main/java/com/xlm/aperiolite/ui/SettingsContent.kt`：设置主页采用 `26sp` 大标题、内缩细分割线分组列表与更宽松行高（`14dp / 13dp`）；子页标题精简为「权限管理 / 连接器」等统一命名。保留 `shownModels`/`shownMemories` 缓存约束。
- `app/src/main/java/com/xlm/aperiolite/ui/AccountConnectorCenter.kt`：连接状态总览重构为纯白分组卡片 + `● 已连接` / `未连接` / `异常` 状态胶囊。
- `app/src/main/java/com/xlm/aperiolite/ui/MainActivity.kt`：主画布渐变柔和化，顶栏左侧菜单按钮与中间模型胶囊统一为纯白细描边样式；`+` 附件菜单升级为 `228dp` 宽、`20dp` 圆角浮层卡片，包含彩色浅底图标徽标与副标题（`上传图片` / `拍摄照片` / `选取视频` / `选取文件`），保留全部原有相机/相册/视频/文件启动逻辑。
- `app/src/main/java/com/xlm/aperiolite/ui/AppDialogs.kt`、`Browsers.kt`、`MarkdownText.kt`、`SettingsMidScreen.kt`：清理残留的旧版硬编码色值（`#E3F0FF`、`#243447`、`#8FC7F2`）。

### 3. 安全细节微调
- `app/src/main/java/com/xlm/aperiolite/tools/MailConnectors.kt`：`sendGmailMessage` 成功提示改为使用清洗后的 `$recipient` 变量，与 `sendOutlookMessage` 保持一致。

## 二、第八节「已知问题」核对结果

| 编号 | 问题项 | 核对结果 |
| --- | --- | --- |
| 1 | `MailConnectors.kt` CRLF 过滤与 HTTPS HostGuard | **基线已具备**：`sendGmailMessage` 与 `sendOutlookMessage` 均已调用 `sanitizeEmailHeaderValue(to/subject)`、`isValidRecipientAddress(recipient)` 与 `HostGuard.requireHttpsForKey(url, token)`；本轮顺手统一 Gmail 返回文本为 `$recipient`。 |
| 2 | `AgentLoopController.kt` 单 `warnedSignature` 漏报 A-B-A | **基线已修复**：已采用 `private val warnedSignatures = LinkedHashSet<String>()` 并在 `madeProgress` 时清空，结合 `LoopProgressTracker.recordAndCheck(...)` 检测相邻重复与 A-B-A 震荡。 |
| 3 | `:app:testDebugUnitTest` 失败用例与根因 | **受沙盒环境限制无法执行**：当前沙盒无 Android SDK / Gradle 且禁用外网下载依赖，因此无法运行完整单测和构建 APK；请推送到 CI 或在 Android Studio 执行 `./gradlew :app:testDebugUnitTest :app:assembleDebug` 复核。 |
| 4 | 聊天附件菜单是否破坏相机/照片/视频/文件启动 | **已核对未破坏**：`launchCamera()`、`photoLauncher.launch(...)`、`videoLauncher.launch(...)`、`fileLauncher.launch(arrayOf("*/*"))` 调用路径与异常处理完整保留。 |
| 5 | 应用接入真实图标、连接器展开、侧栏折叠状态 | **结构保留完好**：仅调整配色、边框、间距与胶囊视觉，未更改 `connectedApps` 图标加载、`githubExpanded`/`expandedMcpName` 展开状态及 `store.sectionExpanded(...)` 持久化键。 |

## 三、六阶段路线图与交付诚实状态

- **阶段 1（基础稳定性与 UI 统一）**：**已完成（UI 设计系统与核心页面）**；**待 CI/真机验证（单测、Lint、APK 安装与触控验收）**。
- **阶段 2（统一 AI Core 与多模型）**：**代码已有架构（保留未删）**，本轮未做协议层重写，需在独立审查阶段结合真实 API Key 回归测试。
- **阶段 3（长期记忆）**：**代码已有架构（保留未删）**，界面随全局色板与卡片规范统一。
- **阶段 4（Agent 自主执行）**：**代码已有架构（保留未删）**，`AgentLoopController.kt` 循环检测已核对使用 `LinkedHashSet`。
- **阶段 5（外部连接器生态）**：**部分完成 / 外部配置阻塞** — GitHub/MCP/Gmail/Outlook 代码与安全校验已保留；Gmail/Outlook 真实 OAuth 登录仍需开发者自行配置 `Client ID` 与 `Redirect URI`。
- **阶段 6（平台生态与开发者能力）**：**未做深度重构** — 插件编辑器、浏览器、悬浮光点、通话等二级模块已通过全局色板/卡片 Token 统一视觉风格，功能逻辑未改动。

## 四、本地验证与打包说明
- 已验证全部修改的 `.kt` 文件大括号/圆括号 100% 平衡。
- 已验证 `PerfBatch3Test.kt` 检查的 `remember(...)` 缓存约束全部通过。
- 因沙盒环境无 Android SDK、无 Gradle、无外网，**未生成 APK**，亦**未运行 `:app:testDebugUnitTest`**。请在具备 Android 构建环境的机器或 GitHub Actions 中执行完整测试与打包。

## 五、v3 补充升级
- `SettingsMidScreen.kt`（备份页）：新增顶部云端/本地备份概览卡（浅蓝圆角云图标、`● 已备份`/`待备份` 状态胶囊、上次备份时间），主按钮改为深灰 `#181A20`「立即备份」，次按钮改为简洁细边框「恢复备份」，底部增加端到端加密提示；原有 `LocalBackup`、`GithubBackup` 与密码校验逻辑完全保留。
- `AccountConnectorCenter.kt`：GitHub 连接器图标升级为 `36dp` 圆角方形浅灰底 `#F1F5F9` 深色符号徽标。

## 六、最终统一收尾（增量包 `AperioLite-UI-Final-Patch.zip`）
- `SettingsMidPart2.kt`（权限管理）：新增顶部浅蓝说明横幅（对齐设计图第 2 屏「权限管理」），明确说明点击跳转系统设置授权/撤销并实时刷新状态，不展示假开关。
- `MainUiComponents.kt`：清理最后一处残留旧绿 `#9ADBB8` → `#22C55E`。
- `AccountConnectorCenter.kt`：统一剩余徽标圆角 `10dp` 与柔和底色 `SettingsVisuals.accentSoftColor`。
- `SettingsMidScreen.kt`：统一 6 处按钮圆角为 `12dp`。
- `GoalModeUi.kt`、`PluginEditorUi.kt`、`MessageVariantBar.kt`、`StepProgress.kt`、`AssistPanel.kt`：已核对全部复用全局共享 Token，无残留旧硬编码色值。
