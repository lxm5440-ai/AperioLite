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
- [ ] Gradle 固定 8.9；不加 org.json 的 implementation 依赖（系统自带，加了与系统类重复打包）；testImplementation("org.json:json:20240303") 是例外且必须保留——本地单测在普通 JVM 跑、android.jar 里 org.json 只是 not mocked 桩，test 依赖只进单测运行时、不进 APK（2026-12-17 Colab 实测 testDebugUnitTest 8 败全是此因）。
- [ ] 先快速检查/小构建验证，再交付；失败先全仓排查同类再修，不只改报错处。
- [ ] 固定签名 CN=Operit2 Fork，apksigner verify 通过再交付，覆盖安装不卸载。
- [ ] 备份导入：校验段不提前用 editor 写入，新增字段只加正式写入区，查重复块。
- [ ] 大型 @Composable 方法（settingsContent/sidebarContent/settingsMid 等）净增前先抽独立成员函数再加内容，不往大方法里继续堆；forEach/forEachIndexed 内 Compose（尤其 RowScope.weight）优先改普通 for 循环。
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

## v0.53.41+116 构建前全面核查（2026-12-16，未构建未推送）
- 方法：除 MainActivity（Compose 依赖本机没有）/LocalModel 外 25 个文件
  用 Gradle 自带 Kotlin 1.9.23 + android-34 android.jar + okhttp/MLKit/
  FileProvider/NotificationCompat/zxing/R 桩实编，修前修后均 EXIT 0；
  LocalModel 对已编子集+llama 桩实编 EXIT 0（llama 真 API 签名未核）；
  MainActivity 过滤式编译：4091 条全是 Compose/zxing/browser/okhttp
  回调桩缺失噪声，无语法错误/return@ 标签错误/重声明，自有符号引用
  均解析（MuseRelay.locked internal 同模块可用，分开编才报）；
  aapt2 资源 compile+link 通过（临时补 zxing 样式桩+package 注入，
  产物已删）；清单 16 个组件类名全对上，R 引用全存在。
- 查出并修（同类全仓扫）：清单闹钟死权限 SET_ALARM+死 queries 删；
  说「闹钟」模型转提醒/脚本直调两条绕行硬拦（toolFromModelCall 带
  用户原话、ReminderTool.run 拦）；天气例子文案换新闻；Tailscale 死
  函数删、museLinkMode 收窄（旧值迁移只留 Data 一处）；账号 custom
  死分支清（Data+界面+verifyAccount）；权限页无障碍/Shizuku 双份去重
  （通道卡只留根权限）；思考程度设置页重复行删、胶囊滑杆快速档修好；
  唤醒灵敏度此前只有说法没有设置——补三档（Store+权限页+门限系数，
  改完约 2 秒生效）；唤醒兜底丢已听指令修（带 EXTRA_WAKE_TEXT）、
  云朵窗 overlay 起不来带指令进主界面、返回值失败走兜底；小组件
  minHeight 110→170dp/targetCellHeight 3 防裁切、备份恢复后刷新；
  增量更新防连点（AtomicBoolean）、清单失败原因分开明说、下载地址
  限 https、verifyApk 加签名证书比对、make_update.py assert 改显式
  raise+输入校验、例子更新 116→117（这版仍整包）；浏览器麦克风只给
  音频资源、清登录等回调再 reload；圈选坐标按层实际尺寸映射；
  默认助手已持有不乱跳设置；插件诚实性：音乐没在放不假装、找文件
  没权限不说空目录、倒数日假日期不记、记账金额取最后一个数字、
  网速查 HTTP 状态、GitHub 查询关响应、计算器尾巴没吃完报错；
  registerAll 宿主版本号改读已装包（调用方硬编码 52/101 已过期）；
  README/ARCHITECTURE/layout-design 已删功能旧文案更新，旧预览图
  layout-preview.svg（含已删大标题/光球/闹钟）删除。
- 教训追加：①构造器尾随 lambda 隐式标签 return@SimpleTool 不可靠
  （v0.53.19 旧教训，这次差点再犯），新代码用显式 action@ 或普通 if；
  ②说有某设置（如灵敏度）先 grep 存储字段+UI+生效点三处齐了才算有；
  ③版本号硬编码进调用参数必过期，读已装包；④工具返回成功前问一句
  「真做了吗」：没在放/没权限/假日期都不能报成功。
- 仍未实编：MainActivity Compose 部分、LocalModel llama 真签名、
  整包 Gradle/CI、真机。构建时重点盯 MainActivity 方法体积与
  Compose API 签名。验收清单见
  workspace/proactivity/ap2-prebuild-audit-2026-12-16/AP2下一版验收清单.md。

### 补记：插件审计（任务B）追加修复（同日，未构建）
- P0 毁灭性命令拦截只在内置终端：根/Shizuku/Termux 三入口统一先过
  TerminalEngine.dangerOf，BLOCKED 直接拒绝；确认卡展示完整命令不截断。
- P0 直达抢占：开应用排除相机/相册/日历/设置/下载目录等系统入口名，
  让给对应插件；提醒不抢「新建日程」；网页搜索去掉「查一下」触发词，
  问句词（怎么/为什么…）不直达插件。
- 清单补 ACCESS_NETWORK_STATE，否则系统状态整体失败。
- 倒数日写入改确认闸门+真日期校验；随机密码改确认且明文不回显
  （不进聊天历史/备份，只进剪贴板）。
- 枚举型工具（音乐/手电筒/设置页）未知动作明说未执行，不反向默认；
  短信正文带过去；日历解析点半/晚上/具体日期/非法分钟；
  读链接限读 512KB、挡内网地址、文案改「摘录」；
  查应用大小写不敏感、异常明说；音量回读；电量未知不明说 -1%。
- 注册表中文工具名查重；registerAll 检查注册结果、失败在插件页明说，
  不再静默吞掉/误开关同名包；代码插件 id 加随机后缀；
  脚本 writeFile 超限明说不静默截断。
- 根命令超时真生效（读线程+waitFor+destroy，输出封顶）；
  Shizuku stderr 独立读线程防管道塞满死等。
- 插件清单每包加「这样说：…」示例；本地模型提示明说不能执行工具；
  SAFE 直达停止后结果标「已停止（工具已执行完）」。
- 复编：非 MainActivity 子集 kotlinc+桩 EXIT 0、0 error；
  LocalModel 对桩 EXIT 0；MainActivity 过滤编译无语法/重定义错误，
  其余为缺 Compose 依赖的级联噪音。整包仍未构建。
- 教训：危险拦截必须在所有执行入口统一过，不能只守一条路径；
  直达路由要给具体工具让路，通用工具（开应用/搜索）触发词不能过宽；
  SAFE 工具不许写文件/落明文。

## v0.53.41+116 CI 失败（Build #65，run 49743683847）
- 现象：assembleDebug exit 1，公开 annotations 无源码行，拿不到第一处报错原文。
- 静态排查：非 MainActivity 25 文件实编通过、资源链接通过、MainActivity 无语法/未解析引用；最可能 MainActivity 大型 @Composable 方法 Method too large（本轮净增集中 settingsContent/sidebarContent/settingsMid），次选 forEach 内 Compose/RowScope.weight 类型推断。嫌疑未证实，待 CI 日志/重建结果确认。
- 修复（v0.53.42+117，本地改，未推送未构建）：抽 4 个独立 @Composable 成员函数（均 ColumnScope 接收者 + with(s) 读同一批 AppState 状态，原处只留调用）——wakeSensitivityRow（唤醒灵敏度）、settingsVersionUpdate（版本与更新卡含增量检查）、settingsWidgetSection（桌面小组件分区，原 val lambda）、sidebarBrowserRow（侧边栏两个浏览器行）；三处 forEach/forEachIndexed 内 Compose 改普通 for 循环（唤醒灵敏度、settingsWidgetSection shortcuts 用 withIndex()、侧边栏浏览器 Triple 列表），RowScope.weight 作用域不变。版本号四处同步 0.53.42+117，增量更新例子同步为 117→118。
- 教训：大方法增量前先抽函数——往 settingsContent/sidebarContent/settingsMid 这类大方法加净增内容之前，先把可独立的区块抽成成员函数腾出方法体积，不要等 CI 报 Method too large（且公开 annotations 无源码行时定位成本极高）；forEach 内 Compose 改 for 循环顺手做，少一类类型推断嫌疑。
- 未验：本地未构建（无 Compose 依赖实编 MainActivity）、未推送、未 CI、未真机；括号深度与引用完整性本地静态检查通过（见当次汇报），真因以重建 CI 结果为准。

## v0.53.42+117 CI 仍失败（Build #66，run 49749716240）
- 抽 4 个 @Composable 成员函数 + forEach 改 for 后 assembleDebug 仍 exit 1（36 秒），公开 annotations 仍无源码行。Method too large 嫌疑基本排除，更像普通编译错误（MainActivity Compose 真依赖签名/类型推断，本地桩编译掩盖）。
- 下一步必须读 CI 日志第一处报错原文再修，不要盲目继续拆。日志页：https://github.com/lxm5440-ai/AperioLite/actions/runs/49749716240/job/153257831120

## v0.53.42+117 CI 失败真因（Build #66 后读日志确认）
- 第一处报错：`Browsers.kt:311 onRequestPermissionsResult overrides nothing`。
  ComponentActivity 下该回调签名对不上（Array<out String> 与父类不一致），
  本地桩编译掩盖，CI 真依赖才报。Method too large 嫌疑排除。
- 修复（v0.53.43+118）：删 override + requestPermissions，改
  registerForActivityResult(RequestPermission()) 启动器（与 fileChooser 同路）；
  全仓扫同类：onRequestPermissionsResult/onActivityResult 只此一处，
  MainActivity 的 requestPermissions 调用本身合法保留。
- 教训：Activity 旧回调（onRequestPermissionsResult/onActivityResult）
  一律不用，统一 ActivityResult 启动器；新 Activity 文件本地桩编译
  过了不算数，签名类错误只有真依赖 CI 能抓。

## v0.53.59+134 CI 失败（Build #69，run 49779092490）
- 第一处报错（本地真依赖实编复现）：`DeviceLink.kt:265 none of the following candidates is applicable: ByteArray/String/ByteString.toRequestBody`——tmp 是 File，OkHttp 4 里 File 没有 toRequestBody，文件要用 asRequestBody。桩编译掩盖（桩里给 File 也写了 toRequestBody）。
- 修复（v0.53.60+135）：tmp.asRequestBody + import RequestBody.Companion.asRequestBody；全仓扫 toRequestBody，其余都是 String/ByteArray，合法保留。
- 教训：OkHttp 请求体扩展分清：String/ByteArray/ByteString 用 toRequestBody，File 用 asRequestBody；新文件桩编译时桩签名必须照真库写，不能顺手给所有类型都加同名扩展。

## v0.53.96+171 CI 失败（Build #76，run 49936782623）
- 现象：assembleDebug exit 1，公开 annotations 无源码行。本地 Gradle
  daemon 仍起不来（客户端连不上 daemon，空项目同样复现，属沙箱环境
  问题）；本地无依赖缓存，改从 google()/mavenCentral() 按 POM 解析
  151 个模块真实依赖（AAR 取 classes.jar）+ android-35 android.jar
  + R 桩，用 kotlin-compiler-embeddable 2.1.21 + Compose 编译器
  插件全仓实编 60 个 Kotlin 文件复现：38 个 error，根因 4 处，
  其余为级联（MuseRelay 的 http 类型被 SharedHttp 错误污染）。
- 第一处真报错：`core/SharedHttp.kt:92:19 unresolved reference
  'Timeouts'`——同一 object 里私有 data class Timeouts（缓存键）与
  object Timeouts（超时预设表）同名冲突，构造调用解析不到 data
  class，key.connectSec 等连带未解析，外部 SharedHttp.Timeouts.RELAY
  也解析不到。修复：缓存键改名 TimeoutKey（定义/缓存 Map 类型/
  removeEldestEntry/构造调用四处）。
- 同类扫（全仓实编即全覆盖，另三处一并修）：
  ① `ui/MainActivity.kt:1264 @Composable invocations can only happen
  from the context of a @Composable function`——AppState 是普通
  inner class（被 remember 住），里面不能用 remember；上下文占用
  五值（contextMsgs/Used/Limit/Ratio/UsageText）按既有规矩改
  derivedStateOf，读到的状态变才重算（原写法除编译不过外，
  contextMsgs 等普通 val 在 AppState 构造时定死，本来就不刷新）。
  ② `ui/MainActivity.kt:2913 returns are prohibited for functions
  with an expression body`——exportTextToDownloads 是 `= try {}` 
  表达式体却在里面 return；改块体 `return try {}`，语义不变。
  ③ `ui/CircleTranslate.kt:474 argument type mismatch: Function1
  vs Boolean`——translateSync(original, onPartial, stream) 尾随
  lambda 绑的是最后一个参数 stream，不是 onPartial；调用改具名
  onPartial = { ... }（另一处位置传参调用合法保留）。
- 修复版本 v0.53.97+172，四处同步（build.gradle.kts、MainActivity
  关于页两处、ap1-parity 标题+记一笔）。
- 复编：全仓 60 文件 EXIT 0、0 error（24 warning 均为既有弃用类）；
  单元测试源码（ReviewFixTest）对主源码产物编译 EXIT 0。未推送、
  未 CI、未装机验收，真因以重建 CI 结果为准；资源链接/dex/打包
  本地未验（无 Gradle），但本轮四处均为 Kotlin 源码级错误。
- 教训：①同一作用域不许 data class 与 object 同名，预设表叫
  Timeouts 时缓存键就叫 TimeoutKey；②AppState 内派生值只用
  derivedStateOf，remember 只出现在 @Composable 里；③函数体里要
  return 就写块体，`= try {}` 表达式体里只能用表达式/throw；
  ④给函数在 lambda 参数后面再加参数（stream），所有尾随 lambda
  调用点都要改具名，否则静默绑错参数。本地桩编译掩盖不了这四类，
  以后大改后先本地真依赖全仓实编再推。

## v0.53.113 版本号被 // 注释吞掉（2026-12-17，Gemini P0/P1 包指出，本地核实属实）
- `app/build.gradle.kts` 第 3 行：`targetSdk=34 // 注释...;versionCode=188;versionName="0.53.113"`，
  // 后整行都是注释，versionCode/versionName 实际没写进 defaultConfig。
  照此构建版本号丢失（默认 versionCode=1），覆盖安装会被判降级装不上，
  增量更新也对不上。本地 grep 能搜到字面量，容易误判已升版。
- 修复 v0.53.114+189：注释单独成行，versionCode/versionName 独立一行，
  并留警示注释；resConfigs 换 androidResources{localeFilters}。
- 教训：升版后核对版本号不能只 grep 字面量，要看它在不在注释里；
  一行多语句的 build.gradle.kts 里绝不在语句中间写 // 注释。

## v0.53.114+189 CI 失败：localeFilters 在 AGP 8.7.2 不存在（2026-12-17）
- 现象：推送后 CI 构建失败，指向 `app/build.gradle.kts` 的 `androidResources{localeFilters+=listOf("zh","en")}`。
- 根因：`localeFilters` 是 AGP 8.8 废弃 resConfigs 时才引入的替代 DSL（官方 API 更新页明说 Resource Configurations 自 AGP 8.8 废弃、改用 localeFilters）；本仓 AGP 8.7.2 里根本没有这个属性，脚本编译期就过不去。Gemini P0/P1 包按新版文档给了换法，没核对本仓 AGP 版本，照抄即挂。
- 修复 v0.53.115+190：退回 `defaultConfig{resConfigs("zh","en")}`（AGP 8.7.2 合法、效果相同，只留中英文资源），注释写明 localeFilters 要等升级 AGP 后再换。没顺手升 AGP：AGP 8.8 要 Gradle 8.10.2+，CI 现在 Gradle 8.9，单升 AGP 会换一种挂法；真要升须 AGP+Gradle+Kotlin 匹配表一起核、单独一版验。
- 同类排查：全仓构建脚本（根/ app build.gradle.kts、settings、gradle.properties、CI workflow）逐项核对 DSL 年代——namespace/compileSdk35（AGP 8.7 支持）、packaging.jniLibs.useLegacyPackaging、resources.excludes、buildFeatures.compose、ndk.abiFilters、isMinifyEnabled/isShrinkResources、kotlin compilerOptions（Kotlin 2.1.21）均为当前版本合法 DSL，且 v0.53.103 已用同一套 CI 构建成功；localeFilters 是唯一超版本项，已清除（grep 全仓无残留调用，只剩注释/记录里的说明）。
- 教训：外部修复包/新文档给的 DSL 换法，先核对本仓 AGP/Gradle/Kotlin 版本支不支持再抄；「已废弃」不等于「当前版本不能用」，废弃替代物往往要更高版本才有。构建脚本改动本地无 Gradle 时至少做版本对照+同类 grep，不能只看语法像对的。

## v0.53.125 推送前拦截：离线唤醒 .onnx 二进制进不了仓（2026-12-17）
- 现象：v0.53.124 起模型三件套 .onnx 直接放 assets/wake-kws/，
  本仓推送通道（快照推送）只收 UTF-8 文本、整包校验，二进制
  文件会让整次推送被拒（不是 CI 失败，是根本推不上去）。
- 修复（同版 v0.53.125+200，构建前）：三件套转 gzip+base64 文本存
  app/wake-kws-model/*.gz.b64，app/build.gradle.kts 新增
  decodeWakeKwsModel 任务构建时解码进生成 assets 的 wake-kws/，
  preBuild 依赖它；tokens/keywords 仍在 src assets。解码后
  SHA-256 与官方模型逐字节一致，OfflineWakeTest 锁死三件套
  哈希。不选 CI 联网下载模型：多一个网络失败点，gzip+base64 仓内
  自包含更稳，代价仓体积 +约 7MB 文本。
- 同类排查：全仓文件逐个 UTF-8 校验，除三件套 .onnx 外只有
  tools/__pycache__/*.pyc（推送时排除，不进仓）和
  .github/workflows/build.yml（推送通道不收 workflow，排除，
  远端已有）。以后任何二进制资产（模型/.so/图片）进仓前先想
  推送通道收不收：要么 base64 文本+构建解码，要么走依赖下载。
- 续：纯 base64 整包快照 11.3MB 推送被 HTTP 413 拒（请求体
  太大，用户已批准但没推成，远端无变化）。改 gzip+base64
  （模型文本 7.4MB→5.5MB）并分两批推：先代码+decoder/joiner，
  再 encoder 单文件；中间提交 CI 会因缺 encoder 失败，以最后
  一批提交的 CI 为准。教训：快照整包大小要控制在约 5MB 内，
  大文本资产分批推。

## v0.53.125+200 CI 失败：build.gradle.kts 里 java.util.* 未解析（2026-12-17）
- 报错：`app/build.gradle.kts:42-43 Unresolved reference: util`，出在 decodeWakeKwsModel 任务的 `java.util.Base64.getDecoder()` 与 `java.util.zip.GZIPInputStream(...)` 两处。
- 根因：Gradle Kotlin DSL 里 `java` 是 Project 的 Java 扩展访问器（`java {}` 配置块），会遮蔽 JDK 的 `java` 包名；写全限定名 `java.util.*` 时编译器先把 `java` 解析成扩展，`util` 自然未解析。普通 Kotlin 源码里这样写没问题，构建脚本里不行——本地只验了模型解码逻辑（python 等价解码哈希一致），没验脚本编译，漏了这一层。
- 修复（v0.53.126+201）：脚本顶部 `import java.util.Base64` + `import java.util.zip.GZIPInputStream`，任务里用短名 `Base64.getDecoder()` / `GZIPInputStream(...)`；文件头留警示注释。版本号递增 200→201 / 0.53.125→0.53.126。
- 同类排查：全仓三个 .gradle.kts（根/settings/app）grep `java.(util|io|net|nio|lang).`，除顶部 import 与警示注释外无残留全限定引用；`org.jetbrains.kotlin.gradle.dsl.JvmTarget`（org 未被遮蔽、历版 CI 已过）保留。模型三件套本地等价解码 SHA-256 与 docs/wake-word-research.md / OfflineWakeTest 锁死值一致（encoder 408bbd74…ae48、decoder 63a22dd6…2c21、joiner 190d4067…dc1），解码逻辑本身无误。
- 教训：构建脚本用 JDK 类一律顶部 import + 短名，绝不写 `java.*` 全限定名；同理小心 `kotlin`/`android`/`dependencies` 等 DSL 访问器名。新增构建脚本逻辑（任务/doLast）本地无 Gradle 时，至少逐个符号核对是不是 DSL 遮蔽名，不能只验业务逻辑等价。

## v0.53.156 单测编译失败（2026-12-21）
- MuseShellLogicTest 引用已删 MuseShellLogic 9 处；本地 UI 清理已删该测试，远程残留须 delete_file 删除，快照推送不删文件。
- Roborazzi 1.82 Kotlin metadata 2.3 与 Kotlin 2.1.21 不兼容；降 Roborazzi 1.59.0、Robolectric 4.14.1。教训：测试依赖升级先核 metadata 与编译器版本。

## v0.53.157 Build127 单测 4 失败（2026-12-21）
- PcExtraToolsTest 4 方法失败（downloadAndTransfer/netAndService/voiceAndSync/questionsDoNotTrigger），338 个中 4 个。根因实现回归非测试过期：DirectRouter.headCandidates 电脑候选名单漏新工具（pc_help/file_transfer/download/net/service/ui/browser/voice/sync），句首优先让 pc_status/pc_clipboard/pc_control 抢路由；且触发条件只认句首「电脑」，取电脑文件/启动电脑服务/同步记忆到电脑等不进候选，SAFE 工具扫描抢先。修复：候选按 PcControlTools 注册顺序全列、句首 14 字内带「电脑」即进候选；PcHelpTool「怎么用」只认整句问电脑本身，「电脑下载怎么用」不直达。
- 教训：新增直达工具必须同步 DirectRouter 句首候选名单，名单与注册顺序一致；同类名单（READ_ONLY_MODEL_TOOLS）混合读写工具不整表放行。

## Build #152 CI 失败（2026-12-21，commit ec9ff7e，run 50744771293）
- 现象：手机端 Build job 2分18秒失败；公开 API 查 steps：失败在
  `gradle :app:testDebugUnitTest`（94 秒），assembleDebug 被跳过；
  3 条 annotations 为 Node20 弃用、setup-java v4 弃用、
  Process completed with exit code 1，无源码行。job 日志公开访问
  403（需登录），拿不到第一处报错原文。
- 排查证据：该提交 5 文件中手机端只有 PcControlTools.kt +9 行
  （PcHelpTool 新增「电脑批量」batch 入口），本地文件与远端
  blob SHA 一致（e7e39b38…）；新分支等价片段本地 Kotlin 实编+
  运行正确（合法 JSON→batch、格式错→refuse、能力清单不变）；
  现有单测无一引用「电脑批量」，PcExtraToolsTest/AuditToolsFixTest
  的电脑路由断言逻辑上不受影响；上一提交 Build #151 同一棵树
  （除这 5 文件）test 步 98 秒成功，本次 94 秒失败，耗时接近，
  更像单测偶发失败/CI 环境问题，而非新代码编译错。真因未证实，
  不冒充已定位。
- 本地处理（未推送、未构建、未装机）：PcExtraToolsTest 新增
  batchEntry 回归测试 4 断言（合法直达 pc_help、格式错命中拒绝、
  疑问句不直达、否定句不直达），注释 kind 数 73→74。同类扫：
  8 个 Risk.SAFE 电脑工具（窗口/进程/文件/状态/剪贴板/帮助/
  网络/浏览器）的写分支（batch/wake/clipboard-set 等）都经
  PcToolBase.match 的 kind 问句闸门（非 PC_READ_KINDS/
  PC_CONTENT_KINDS 且疑问/否定→不命中），pc_help 不在
  READ_ONLY_MODEL_TOOLS，模型疑问句也拦得住，无同类漏网。
- 下一步：等用户点头推送后看 CI 是否复现；若再红，必须登录读
  job 日志第一处报错再修，不盲改。教训：新入口（尤其写操作挂
  SAFE 工具）同批补路由回归测试，别等 CI 红了才发现没覆盖；
  annotations 无源码行时先用公开 API 定失败 step，再谈根因。

## PcExtraToolsTest.batchEntry 第66行失败（2026-12-21 续）
- 推送回归测试后 CI 红在 batchEntry 第 66 行：
  `电脑批量 [{"kind":"status"}] 可以吗` 期望不直达，实际命中 pc_help。
  根因：尾巴「可以吗」让 JSON 不以 `]` 结尾，PcHelpTool 走格式
  拒绝（refusal 非空）；PcToolBase.match 旧版 `refusal.isEmpty()`
  豁免问句/否定闸门，拒绝分支绕过闸门直达。不是偶发，是新测试
  真抓到闸门漏网，Build #152 同类风险成立。
- 修复：PcToolBase.match 去掉 refusal 豁免，拒绝分支同样受
  问句/否定闸门管；命令式拒绝（无问句/否定）照常命中明说，
  只读/内容型 kind 豁免不变。同类扫：全仓 refusal.isEmpty 只有
  这一处；新增断言关机 batch+可以吗、格式错+可以吗、电脑唤醒
  设备 xyz+可以吗不直达，命令式唤醒格式拒绝仍命中 pc_net。
- 教训：拒绝也是直达触发，闸门不能按 refusal 豁免；写入口挂
  SAFE 工具时，格式拒绝路径要和成功路径一起过问句/否定测试。

## USE_BIOMETRIC 漏声明真机崩（2026-12-21 19:19）
- 现象：点密钥栏「显示/复制」崩，`SecurityException: Must have
  USE_BIOMETRIC permission`，栈 SecretGate.unlock
  (MainUiComponents.kt:256) `BiometricManager.canAuthenticate`。
- 根因：用系统 BiometricPrompt 时只写了代码、清单漏
  `USE_BIOMETRIC`；普通权限不声明编译不报错、真机才抛，且
  canAuthenticate/authenticate 都没兜底，异常直穿点击处理崩界面。
  minSdk 28 不用旧 USE_FINGERPRINT。
- 修复（本地，未构建）：清单补 USE_BIOMETRIC；SecretGate
  canAuthenticate 改 runCatching 查不到当未知继续走弹窗，弹窗
  构建/拉起包 try/catch 失败关门（不显示、明说「系统验证
  打不开，未显示」），绝不因验证打不开就放行密钥。
- 同类扫（未声明普通权限、被 runCatching 吞成静默失败）：
  ACCESS_WIFI_STATE（connectionInfo 读不到）、
  MODIFY_AUDIO_SETTINGS（通话 am.mode/isSpeakerphoneOn 切不动）、
  VIBRATE（提醒通知不震）、BLUETOOTH/BLUETOOTH_ADMIN
  maxSdkVersion=30（Android 11 以下配对列表，12+ 已有
  BLUETOOTH_CONNECT），一并补清单。已核无同类：前台服务类型
  dataSync/microphone 权限齐、SCHEDULE_EXACT_ALARM/
  USE_FULL_SCREEN_INTENT/POST_NOTIFICATIONS/WAKE_LOCK 已声明、
  蓝牙配对列表两处已 catch SecurityException、手电筒
  setTorchMode 不用 CAMERA、无 Vibrator/NFC/电话/短信直调。
- 回归锁：新增 ManifestPermissionTest 读清单断言上述普通权限
  齐全，下次删/漏清单 CI 单测先红。
- 教训：新用系统服务 API 先查它要的清单权限（普通权限最容易
  漏，编译和模拟都不报）；验证类入口异常必须失败关门+明说，
  不能崩也不能放行。

## 视频画面提示词参数没给清反复失败（2026-12-21 19:35）
- 现象：粘贴「画面：二十五岁国风美女…| 角色：…」，
  MiniMax 调 generate_video 不填 text，报「参数没给清」，
  连试两次都一样。
- 根因：原话不含「生成视频」触发词，直达路由不命中；
  落到模型后空参兜底又要求原话命中工具触发词才退回
  原话，双重落空。模型填 prompt 字段也不认（只认
  text/query/input），整段 JSON 会被当指令文本。
- 修复（本地，未构建）：DirectRouter 新增
  isVideoScenePrompt（首行画面：/生成视频+画面行/
  生成+长视觉提示词/单行分镜角色：），单段直达
  generate_video、多段直达 video_make，全文作 text
  不经模型填参；routeAll 不拆剧本；mediaGenPrompt
  剥画面：标签。toolFromModelCall 认 prompt/scene/
  description/content 等字段；内容型工具（生成图片/
  视频/制作视频/翻译/搜索/朗读/摘要）空参时原话全文
  作 text，删文件/终端等动作工具空参仍拒。
- 回归锁：AuditToolsFixTest 新增
  videoScenePromptDirectAndEmptyArgFallback（直达判定、
  讨论句/生成文章不误触发、剥标签、空参兜底、
  prompt 字段、动作工具空参仍拒、剧本不拆件）。
- 教训：粘贴式内容指令（画面：/剧本）本身就是完整
  参数，直达层要认内容形状，不能只认触发词再指望
  模型把全文抄进 text。
- 补充（同日）：直控 generate_video 需确认但手机没弹框。
  根因：ApCommand NEED_CONFIRM 只写回执「请用户在手机
  确认」，从没把确认送到界面，手机上无处可点。
  修复（本地，未构建）：待确认落盘（10 分钟过期、进程
  被杀重开还能弹）+ 前台界面回调弹窗 + 后台高优先
  通知/全屏拉起（带内部令牌防注入）；点执行真跑工具、
  更新原指令回执终局并回推中转+队列，取消明说未执行；
  点框外不作废防误触。协议文档同步。

## 2026-12-21 生成确认/固定句式（v0.53.166 本地）
- 用户原话：「给我修改不要这样子确认」「必须说的一板一眼
  才能执行很麻烦」。生成图片/视频/制作视频/参考图生图/
  口型对齐全部免确认直执行（含 Muse 直控 generate_video
  不再 needs-confirm）；中央闸门 Tools.kt 三处生成名单清零，
  只保留浏览器/电脑/MCP 真付款下单关键词确认，注入触发
  发送/删除确认不变，禁止级仍拒绝。
- 自然说法直达 DirectRouter.naturalMediaGenTool：来个国风
  美女视频/把这段做成视频/照这个画面来一段/来个国风美女图
  等不要求固定句式；讨论提问（怎么/原理/怎么样/吗）、否定、
  看视频/来个电话不误触发。mediaGenPrompt/剧本解析剥自然头尾。
- 同类扫：确认文案（工具说明/帮助/系统提示/目录/roadmap）、
  空参兜底（已有内容型全文兜底）、权限清单
  ManifestPermissionTest 已锁普通权限。
- 回归锁：AuditToolsFixTest.generationNoConfirmNaturalPhrasing。

## MainActivity:452 LaunchedEffect 放进 AppState（v166 CI 红）
- 现象：v0.53.166 推送后 CI 编译失败，MainActivity.kt:452。
- 根因：直控待确认的两个 LaunchedEffect 写进了普通类
  AppState（非 @Composable），组合函数不能在类初始化里调。
- 修复：AppState 只留 refreshApPendingConfirm() 普通函数，
  两个 LaunchedEffect 挪到 @Composable
  initLaunchersAndEffects（回调注册+tick 补弹语义不变）。
- 同类扫：AppState 范围内 LaunchedEffect/remember 只剩
  @Composable 类型声明与注释，无其他误放。
- 教训：给 AppState 加状态时 effect 一律去
  initLaunchersAndEffects，类里只放状态和普通函数。

## 2026-12-21 视频横屏黑边/平面动漫（v0.53.167）
- 现象：生成视频横屏带黑边、平面动漫非 3D 国漫，用户
  「质量太差」「是不是工具的问题」。
- 根因：MediaGen 智谱分支只给 cogvideox-2/3 传 size，
  flash 免费档只靠提示词写「竖屏9:16」；风格词全靠用户
  写，工具不补；无先图后视频，脸定不住。
- 修复：flash 也真传 size=720x1280（默认竖屏，横/方
  明说才改）+quality/fps/duration/watermark_enabled=false，
  去参重试只去点名参数保 size；人物/漫剧自动补 3D 国漫
  漫剧风词（真人/写实明说才走写实，非人物不强塞）；
  人物默认先图后视频（定型图 base64 image_url，失败退
  文生并明说，可说「不要先图」关）；prompt 限 512 字
  截场景保风格；成品回报实际尺寸竖/横明说。
- 同类扫：OpenAI 视频默认竖屏 size、方舟默认 --ratio
  9:16、生图提示词同补风格+竖版。
- 回归锁：AuditToolsFixTest.videoToolOptimization。
- 未验证：真机 0；flash 图生视频主体锁定外部实测弱，
  先图主要定风格/构图，不承诺锁脸。

## 2026-12-21 生成模型悄悄落回免费档/定型图比例不对（v0.53.168）
- 现象：用户问「不能根据我现有模型自动吗」；排查确认
  默认免费优先，配了聊天模型时视频悄悄用 cogvideox-flash，
  结果不说实际模型；定型图 768x1024（3:4）喂 9:16 视频。
- 根因：pickRoute 只分「本身是生成模型/供应商默认/原生默认」，
  同组不分画质高下；生图竖版尺寸写死 3:4；定型图喂入前
  不裁比例，MIME 全标 jpeg。
- 修复：MediaGenSupport.qualityScore 画质分（家族基线+代次/
  Pro 加分，flash/lite/fast/mini 大减分，日期串封顶）；
  pickRoute 已配生成模型组内按画质分选最好，其次供应商
  默认，最后原生默认兜底，同分实证成功/当前配置优先；
  进度/确认卡/结果明示实际模型+档位+来源，定型图模型
  也明示；生图竖版改 768x1344（智谱档内最接近 9:16，
  硅基/通用 720x1280）；定型图喂入前居中裁到视频比例
  （只裁不拉伸，JPEG 92），比例已对原样透传，MIME 按
  真实字节拼。视频工坊进度同明示模型。
- 回归锁：AuditToolsFixTest.mediaAutoPickBestQuality。
- 未验证：真机 0；只有免费档时仍是免费档画质上限，
  只是会明说，不假装变好。
- v168 首推 CI 编译红：DataGuards.kt:329 正则里写了
  单反斜杠加点，Kotlin 普通字符串非法转义；改双反斜杠。
  同类扫全仓 Regex 字符串，其余均为双反斜杠或原始字符串，
  只此一处。
- v168 并入：打开手电筒后只说「关闭」反问说清——直达
  路由无上下文。修 DirectRouter.contextualToggleText
  承接最近 6 条对象（手电筒/蓝牙/勿扰/静音），主聊天/
  通话/唤醒窗三入口接线，否定/疑问不承接。失败恢复
  内部提示原拼进工具结果漏到界面：formatToolQueueResults
  默认剥【失败恢复】，forModel 才保留。


## 2026-12-21 保存上一条不承接/聊天慢模型（v0.53.169）
- 现象：助手给代码说存成美女.html，用户说「你给我保存
  为html文件」，AP 等 glm-5.4 首字 15.7 秒后反问固定
  句式，失败恢复内部提示又外露（v168 已剥）。
- 根因：写文件只认「写文件 文件名：内容」，无上一条承接；
  日常聊天死用当前慢旗舰，不看已有快配置。
- 修复：ContextualSave 识别保存/存成/导出上一条、刚才
  代码、html 文件，从上一条提取匹配扩展名的代码块（无
  代码块取全文）合成 write_file 直达，主/通话/唤醒三
  入口接线，取不到明说未执行不落模型；ModelRoles.
  speedScore/pickFastChat 日常聊天当前慢且已有明显更快
  配置时借快模型说话不切换配置，工作/看图/本地不换，
  纯聊天不抢支持工具模型，自动工具路由聊天嘴巴同选快。
- 回归锁：AuditToolsFixTest.contextualSaveAndFastChat。
- 未验证：真机 0。

- v169 全面审计并入（用户要求先核查所有别一次一次改）：
  死板句式 282 行/37 文件、缺参反问 166 处、内部外露
  真漏 1 类 5 出口、确认问题 9 类、空参覆盖缺口、
  权限漏声明 3 个。核心原则写进系统提示：用户话最高
  指令，必须结合上下文记忆理解执行任何要求，不完整指令
  补全执行，不得因句式不完整拒绝反问；直达只加速确定
  意图。仅保留付款终点/毁系统/注入确认。修：模型填参
  改上下文补全指令、候选筛选短指代不收窄、空参兜底
  扩内容/只读/open_app/提醒、假空参过滤、截断放宽、
  触发词话术清除、失败恢复逐段剥+fallback 不漏、付款
  标记模型伪造剥除、注入识别扩面、保存/开关/删除同义
  扩、再来一次/继续承接、速度分分词防 gemini 误判、
  看图模型不借聊天、总结选快、权限补 3 并扩回归锁。
- v169 CI 编译红：Tools.kt:514 正则单反斜杠 s 非法转义，改双反斜杠；同类扫全仓 Kotlin 字符串非法转义只此一处（原始字符串除外）。
- v169 CI 两单测失败：①ToolCandidateSelector 按长度
  <=12 不收窄，误伤明确短指令「帮我联网搜索今天的
  新闻」，selectorNarrowsWhenConfident 红；改只对指代/
  承接词不收窄。②总结自动选快后当前慢旗舰借快配置，
  autoSummaryCurrentFirst 旧断言仍锁当前优先；更新断言
  为借快（glm-4.7-flash），当前已快则尊重当前。
- 更正：第二条实为 contextualSaveAndFastChat:476，
  保存承接文件名裸匹配把「把代码存成美女.html」前缀
  吞进文件名；改先认存成/保存为/命名为后文件名。
  CI 注解定位法：build.gradle.kts 单测失败发 ::error
  注解，公开 annotations API 可读失败类/行号。

## 2026-12-22 已有框架优化攒批（本地未构建）
- 全面核查三路：路由/上下文、工具/权限、UI/性能。P0：提示词
  最高指令与先问确认矛盾、选工具拿不准降级、ZeroActionGuard
  放行反问、单件直达无参闸门绕付款确认卡。已本地修。
- 空参收口、选快看图误伤、视频版式/时长、唤醒窗核心/再来
  一次/历史30、插件注册挪后台、提醒通知权限、打开应用
  shell 前台核对。未构建未推送，等用户说构建。
- 2026-12-22 声纹两级听并入本批：WakeVoiceprint 频带
  对数占比实测本人基频 120→122Hz 相似度掉到 0.37
  （近零频带对数炸开），改占比四次根压缩后本人 0.986、
  异声 0.10~0.38；回归锁 WakeVoiceprintTest 6 项。
  默认只记分不拦、严格只拦 STRANGER、fail-open。

## 2026-12-22 v0.53.170 首推 CI 两单测失败
- 现象：全量单测挂 2 项，编译过。①isQuestionForm
  「可以把灯关了吗」被判提问：请求式动作词表只有
  关闭/关掉，没有关了/关上/开一下等自然说法；扩动作
  词表并认能不能/可不可以/能开头，关心等信息疑问
  不误伤，回归断言补 2 条。②总结自动选快后
  ModelRolesTest 旧断言仍锁当前优先（v169 只更新了
  AuditToolsFixTest 一处）：当前慢旗舰借快模型是既定
  行为，更新断言为借 p1 并补当前已快尊重当前。
- 二推仍挂 2 项：把请求式扩到能不能开头与模型调用
  疑问硬闸冲突（能不能打开微信锁为提问不执行，
  能不能帮我打开才是请求），回退只认可以+动作；
  微信是什么漏判提问，QUESTION_WORDS 补是什么。

## 2026-12-22 v0.53.170 真机验收失败：去界面贴纸落模型（本地攒批未构建）
- 现象：附抖音截图说「去除多余的部分，还有贴纸」，AP 回
  「没有图片处理通道…切到支持工具调用的模型」长篇。
- 根因：remove_watermark 只认去水印说法；本地真没裁剪工具；
  RefusalGuard 不认「没通道/让用户换模型」形状，isOwnTask
  也不认多余的部分/贴纸，拒绝原样上屏。
- 修复：新增 image_crop 本地裁剪/去界面/去贴纸（自然说法
  触发、截图预设裁上10%/下16%/右13%、显式边百分比/像素、
  正方形，组合指令先裁再中间贴纸 inpaint 一次出图）；
  同批补 image_rotate/image_filter/image_text（旋转翻转、
  滤镜美颜本地调色柔化、加文字水印位置透明大小），工具
  192→196；附图直达名单+句首路由+拒绝兜底本地直达带附图；
  RefusalGuard 补没通道/换模型形状与改图类 ownTask，交接
  文案去掉教换说法换模型；没配 Gemini 时明说缺什么并给
  本地替代。真没工具只剩视频去水印（单独一批）。
- 回归锁：WatermarkRefusalTest 新增触发/裁剪解析/组合/
  没通道拒绝/旋转滤镜加文字/全局场景矩阵共 8 项
  （原 7 项共 15 项，桩编译实跑 15/15）。
- 未验证：真机 0，未构建未推送未升版本，等用户说构建。

## 2026-12-22 全局逻辑优化（用户定调：不用具体例子，全局优化逻辑）
- 顺序定死：理解目标→先查本地直达→能办真执行→核对→
  先报结果。模型只理解补全不是批准者，本地能办不先问
  模型、不先讲目标分析。
- 决策路径改动：①附图多件改图逐件直达队列（原只办第一件）；
  ②悬浮窗模型拒绝先本地直达真办（原直接通俗交接）；
  ③模型假 tool_calls 先本地直达（原报错让用户换模型）；
  ④系统提示/交接/替换文案全去掉教换模型换说法（主聊天/
  悬浮窗/纯聊天能力说明/ZeroAction/FakeToolCall 共 8 处）；
  ⑤语音候选词补改图类+同音纠错帖纸/才剪/去水银。
- 场景矩阵单测 1 项覆盖附图/组合/疑问/请求式/否定/拒绝
  后本地/纯聊天直达/交接文案，WatermarkRefusalTest 共
  15 项桩编译实跑全过；全量 Gradle 本机内存满 daemon 起
  不来没跑成，构建批 CI 补（上一版全量 378 过）。

## 2026-12-22 自用不设道德门槛（用户定：道德底线啥的自用不需要）
- 扫：系统提示（主聊天/本地模型/悬浮窗两路/OneShot 默认/
  子代理/第二意见）、限定词注入、改图工具描述、RefusalGuard
  形状与交接文案。翻译路只输出译文不注入（防污染译文）。
- 改：自用事务（自己照片/文件/设备/账号）直接办，不道德
  审查、不版权预设、不要求证明是自己的材料；补齐本地模型、
  悬浮窗路由路、OneShot、子代理、第二意见 5 处原缺此句的
  提示，限定词硬规矩明说只有付款终点/毁系统/注入确认三
  例外+停止/真执行，不含道德门槛；裁剪/旋转/滤镜/加文字
  描述补不要道德拒绝（去水印/参考图原已有）。
- 兜底扩全：RefusalGuard 新增道德底线/政策合规/不被允许/
  无法提供帮助/要求证明是自己的/未经授权/尊重版权/建议
  正版/擅自去除 9 类形状，ownTask 扩到改文件/导出备份/
  锁屏/账号等自用事务，流式扣住前缀补政策类开头，诚实
  失败放行不再被政策/合规/授权词绕过。入口主聊天流式/
  非流式/本地模型/悬浮窗原已一致接线，本批只扩形状。
- 回归锁：WatermarkRefusalTest 新增道德门槛拦截+三例外
  仍生效 2 项（共 17 项）；RefusalGuard 真实代码抽取桩
  编译实跑新增断言全过。全量 Gradle 本机内存满 daemon
  起不来没跑成，构建批 CI 补。未构建未推送未升版本。
- v171 首推 CI 挂 1 单测：ZeroActionGuard.handoffText
  文案改「已让模型重试一次」后 RoborazziMimirTest 旧断言
  仍锁「已驳回一次」；更新断言，同类扫全仓只此一处。

## 2026-12-22 视频去水印本地工具（本地攒批未构建）
- 新增 remove_video_watermark（imageedit 包，工具 196→197）：
  自然说法直达（视频去水印/去掉视频右下角的水印/把视频里
  的水印去掉，附视频光说去水印也认），疑问/否定不误触发，
  与图片去水印不互抢（句首登记排图片前+图片 match 守卫）。
- 附视频通道：AttachedVideoHolder 一次性 5 分钟存 uri；
  大视频（>20MB）只挂 uri 不读 base64，本地处理照常，
  发 Muse 明说超限；发送时附视频直达不再被「普通模型
  读不了」挡，多附件只办一件另一份保留待发。
- 管线零新依赖零新权限：MediaExtractor+MediaCodec 解码
  Image 平面按 stride 整行拷贝、只修水印区域快速填充
  （边缘延伸+横竖插值，O(区域)，不用 inpaint 逐层扩散）、
  AVC 编码、音频压缩数据原样搬轨合回（VideoMux 加旋转
  标记+uri 音频源），时间戳原样对齐；位置词按显示方向
  解析映射回编码坐标，旋转标记保留。限 3 分钟/1080p
  超限明说出路，HDR/10 位明说不支持；进度百分比、每帧
  查 Stop 可停删临时文件；新视频另存 Movies/Aperio
  回读核对时长/大小才报成功，原视频保留。
- 顺带修文件名关键词吞指令词（去掉海边.mp4→海边.mp4，
  图片版同类一并修）。
- 回归锁：VideoWatermarkTest 新增 9 项（触发/疑问否定/
  不互抢/位置旋转映射/快速填充/限幅边界/HDR/附视频
  暂存/句首路由），真实代码抽取桩编译实跑 9/9；
  新工具+改图工具整文件桩编译干净。Gradle 本机内存满
  daemon 起不来没跑成，构建批 CI 补。
- 未验证：真机 0（解码 Image 输出/竖屏方向/音画对齐/
  长视频发热靠装上验），未构建未推送未升版本，
  等用户说构建。
