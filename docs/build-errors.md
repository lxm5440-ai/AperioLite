# AP2 构建报错记录（防重犯）

## 2026-12-15 v0.12.0 Build #12 失败
- 运行：https://github.com/lxm5440-ai/AperioLite/actions/runs/49427998809 （commit 00ac947，1m2s，assembleDebug 失败）
- 报错（父级转述）：`BackupManager.kt:97,109 Unresolved reference toString`
- 本地核对：仓库无 `BackupManager.kt`；对应文件是 `backup/Backup.kt`，97/109 行正是 httpFail/netFail 两处字符串模板 return。全仓 `.toString()` 逐处核对接收者类型（JSONObject/JSONArray/StringBuilder/CharBuffer 等）均应可解析，本地无 Kotlin 工具链未能复现原文。
- 修复（v0.12.1+14）：97/109 改显式字符串拼接；Backup.kt 内其余字符串模板一并改拼接；恢复信封 `out.toString(charsetName)` 改 `String(out.toByteArray(), Charsets.UTF_8)`；加密信封与 Data.exportBackup 的链式 `.toString()` 改先赋显式变量再 toString。全仓同类排查：其余 toString 接收者均为非空具体类型，保留。
- 教训：备份相关代码不用字符串模板拼错误文案、不用链式 put 直接 toString，先赋变量；推送前按本地检查清单逐项过。

## 本地检查清单（推送/构建前逐项）
- [ ] 全仓 grep `.toString()`，逐处确认接收者是非空具体类型（JSONObject/JSONArray/StringBuilder 等），不是 Unit/nullable/链式 put 结果；备份代码先赋变量再 toString。
- [ ] 备份错误文案用显式拼接，不用字符串模板。
- [ ] 括号平衡为 0；版本号 versionCode 递增、versionName 同步。
- [ ] Gradle 固定 8.9；不加 org.json 依赖（系统自带）。
- [ ] 先快速检查/小构建验证，再交付；失败先全仓排查同类再修，不只改报错处。
- [ ] 固定签名 CN=Operit2 Fork，apksigner verify 通过再交付，覆盖安装不卸载。
- [ ] 备份导入：校验段不提前用 editor 写入，新增字段只加正式写入区，查重复块。
- [ ] 先声明后用：局部函数/启动器引用的状态与函数必须先声明（局部变量不提升）；return@标签与实际函数名一致（如 return@rememberLauncherForActivityResult、return@OutlinedButton），改名/搬移后全仓 grep 复查。

## 2026-12-15 v0.31.2 Build 失败
- 运行：https://github.com/lxm5440-ai/AperioLite/actions/runs/49456500266 （commit d0b04b4，assembleDebug 失败）
- 报错：`data/Data.kt:1210,1213,1216 Unresolved reference: editor`。备份导入里代码插件写入块被重复插入到 `editor` 声明之前，正式写入区已有一份相同代码。
- 修复（v0.32.0+37）：删掉声明前重复块，保留校验后一次性写入；全仓排查同类先用后声明/重复写入块。
- 教训：备份导入只在全部校验后写一次；新增字段只加在正式写入区，不在校验段提前写。

## v0.34.0 Build 失败（run 49459721896，commit 874c194）
- assembleDebug exit code 1，公开日志不可见。审计大批修复后首编失败，正在定位第一处报错；修复进 v0.34.1，定位后补记根因。
- 根因定位（本地同版本实编）：Data.kt 墓碑 Set 用 takeLast（Set 无此扩展）+ MainActivity 检查更新 Regex 引号双重转义语法错误，其余为连锁报错。修：toList().takeLast、Regex 改单转义。教训：Set/Collection 区分 takeLast；python 写 Kotlin 转义后必须实编或 grep 复查。

## v0.41.0 Build 失败（run 49470991626，commit de2aea4）
- assembleDebug exit code 1，公开日志不可见。审查无未解析引用/重复声明；最可能 App() 单函数过大（约6200行）触发方法体积上限。
- 修复（v0.41.1+55）：设置区、侧边栏拆成独立 @Composable lambda；同时加扫码配对（连接 Muse 二维码、扫对方码、电脑/旧手机节点二维码，zxing）。
- 教训：App() 不再堆 UI，新界面拆独立组合函数/lambda；失败先看 CI 任务名区分编译/dex/资源阶段。
- v0.41.1 run 49472154407、v0.41.2 run 49475874120、v0.41.4 run 49476223776 均 assembleDebug 失败，公开 annotations 无源码行。需登录浏览器读 CI 日志第一处报错再修，不要盲目继续拆分。

## v0.41.3 Build 失败根因（run 49476223776）
- 第一报错：`core/MuseRelay.kt:76:57 break/continue in inline lambdas experimental`，`ifEmpty { continue }` 在 inline lambda 里用 continue。
- 修复（v0.41.4+58）：改普通 if 判断；全仓排查同类 lambda 内 break/continue，仅此一处。教训：循环控制不用在 ifEmpty/ifBlank/let/forEach 等 lambda 里，改 if 或 return@label。
- 同步优化：云端中转有待回任务时 2 秒轮询，5 分钟后 5 秒，30 分钟后/空闲 30 秒省电；发送后立即同步。

- v0.41.4 run 49476657307 仍失败，本地 Kotlin 实编第一报错：`data/Data.kt:626 incorrect character literal`，反斜杠字符只写了一个。修复 v0.41.5+59 改双反斜杠；教训：python 写 Kotlin 转义后必须本地实编。
- 本地实编继续定位：MainActivity App() 后多一个 `}` 把类提前关闭，后面成员函数全变 local function 连锁未解析。修复 v0.41.6+60 删多余闭合括号。

## 2026-12-15 最新知识核查（v0.51.0+70）
- 官方现状：Kotlin 2.5.0（2026-12-02）；Compose 1.13.1 / BOM 2026.12.00，需 Kotlin 2.2+、compileSdk 37.1、AGP 9.2+；Material 2 已弃用，FlowRow 后续由 FlexBox 替代，旧 BasicTextField/VisualTransformation 在 1.13 弃用。
- 本版不硬跳 AGP9/compile37（单独迁移）：匹配升级 AGP 8.7.2 + Gradle 8.9 + Kotlin/Compose 编译器 2.1.21 + compileSdk 35（targetSdk 仍 34，避免 edge-to-edge 行为突变）+ Compose BOM 2025.02.00 + activity-compose 1.10.1 + core-ktx 1.15.0。
- 核查：无 Material 2、无旧 BasicTextField；FlowRow/PasswordVisualTransformation 在当前 BOM 仍可用，升级 1.13 前再迁 FlexBox/TextFieldState；实验性 OptIn 仅 ExperimentalLayout/Foundation；lambda 内无 break/continue。
- kotlinOptions 改 compilerOptions（新 DSL）。
- 检查清单追加：升级先查 Kotlin↔Gradle↔AGP↔compileSdk↔BOM 匹配表；compileSdk 与 targetSdk 分开；弃用 API 先 grep 再升级；实验性语法不用。
- 截字核查：按钮默认内边距过大+固定高度导致「注册入口」等被截；全界面按钮改小内边距、height 改 heightIn(min)，长文案改短。
- v0.51.0/0.51.1 CI 失败根因：MainActivity sendPcCommand 先用后声明 nodeInboxTick（局部变量不提升）。修复 v0.51.2 声明上移；教训：局部函数引用的状态先声明。
- v0.52.0 CI 失败：状态变量 key 遮蔽 Compose key()。修复全限定名；教训：状态变量不用 key/value 等框架名。
- Method too large：dialogContent/settingsContent 超大 lambda 拆小；语音胶囊、侧边栏对话列表进 v0.53.0。

## v0.53.1 Build 失败（run 49497564153）
- 第一报错：`BuiltinPlugins.kt:190:41 Unresolved reference DIRECTORY_DOWNLOAD`。Android 常量正确拼写是 `Environment.DIRECTORY_DOWNLOADS`（复数）。
- 修复（v0.53.2+77）：BuiltinPlugins.kt 与 MainActivity.kt 两处同类一并改复数；全仓 grep DIRECTORY_/Environment. 无其他错误常量。
- 教训：写 Android 系统常量先核对官方拼写（DOWNLOADS/DOCUMENTS/PICTURES 多为复数），推送前 grep DIRECTORY_ 复查。

- v0.53.19 CI 失败（run 49505385129，公开标注无源码行）：本地函数前向引用（parseExpr 调未声明的 parseTerm）+ 构造器尾随 lambda 隐式标签 return@SimpleTool 不可靠。修复：局部函数按被调用顺序声明（factor→term→expr），lambda 显式标签 action@{ } + return@action。以后新代码禁用局部函数前向引用和隐式构造器标签。

## v0.53.20 CI assembleDebug 失败（公开日志无源码行）审计修复 v0.53.21+96
- 方法：本地无网络拉不到依赖，改用 Gradle 自带 Kotlin 编译器 + android.jar + okhttp/zxing/llama/NotificationCompat 桩实编：除 MainActivity/LocalModel 外全仓子集、再全仓含 MainActivity 过滤桩噪声。重点新文件 VirtualScreen/ShizukuChannel（反射调官方 API，13.1.5 签名变化不影响编译）/AccessServices/TerminalEngine/PortraitCaptureActivity/PcRelay 本身零错误，MainActivity 对它们的引用签名逐项核对无误；return@ 标签、when 穷尽（ChannelState/TerminalEngine.Danger/Channel/Need）、实验性 OptIn（FlowRow/combinedClickable 均在已 OptIn 函数内）无误。
- 真错误 1：BuiltinPlugins.codePack 公开函数推断返回 Pair<PluginManifest, 匿名 Plugin>，报 public function exposes local return type。修复：codePack 与 pack 都显式声明返回 Pair<PluginManifest, Plugin>。教训：返回匿名 object 的函数必须显式声明返回类型。
- 真错误 2：计算器 parseFactor 前向引用后声明的局部函数 parseExpr（互递归），Unresolved reference。修复：parseExpr 改先占位 var lambda 再赋值。教训：局部函数互递归不能靠声明顺序，必须占位 lambda 或抽类。
- 真错误 3（主因）：MainActivity 括号错位三处——settingsTerminal、settingsAccount 末尾各多一个 `}`，dialogMessageActions 末尾少一个 `}`。后果：MainActivity 类在 settingsMid 处提前关闭，dialogContent 变顶层函数、其后全部成员函数变 local function（private 不适用、AppState/streamChat/mainRoot 等未解析连锁）。修复：删两处多余闭合、补一处缺失闭合；全文件括号深度复查：成员函数 depth=1、分区 val depth=3、final=0。
- 教训：拆大函数/搬 lambda 后必须跑括号深度检查（成员函数与分区 val 深度对齐），不能只看总括号平衡——错位时总数仍平衡。检查清单追加此项。
- 验证：修复后子集实编 exit=0；全仓桩编译中 private-local/AppState/streamChat 等连锁错误清零（剩余为 Compose/androidx 桩缺失噪声）。未推送、未 CI 构建，真机/CI 验收待用户放行。

## v0.53.30 CI 失败（run 49703257564，commit bee0c80）
- 第一报错（静态审计定位）：`data/Data.kt` Store 类两个 companion object，Kotlin 只允许一个。启动优化新加的进程内缓存 companion 与原有账号 companion 撞车。
- 修复（v0.53.31+106）：旧 companion 的 ACCOUNT_TYPES/CLOUD_AUTO_CHOICES 并入新 companion，删旧块；全仓 grep companion object 无其他同类重复（AccessServices 两个分属不同类，合法）。
- 教训：给已有类加 companion 前先 grep 该类是否已有 companion，有则合并字段，不新开第二个。

## v0.53.31 CI 失败（run 49704857669，commit 2404943）
- 本地真实依赖实编定位 3 处 error：Data.kt importBackup 表达式函数末尾加 invalidateProfileCache() 顶掉返回值（return type mismatch Boolean/Any）；Tools.kt dumpNodes attr() 空安全链中途退回普通 `.replace` 两处（nullable receiver）。
- 修复（v0.53.32+107）：invalidateProfileCache() 后加 true；两处补 `?.`。修后全仓实编 EXIT 0。
- 教训：表达式函数末尾加副作用语句要保留返回值；`?.` 链每一步都保持 `?.` 或先 orEmpty()。
