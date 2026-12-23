# 瘦身收口六隐患（2026-12-23，本地攒批未构建）

> 范围：安全等价改动，不改路由/闸门/话术，模型是主不变。
> 未构建、未推送、版本号未改。并行拆文件批在改
> Data / BuiltinPlugins / FloatingDot / MainActivity，
> 本批未碰这 4 个文件（哈希核过：前三未变，MainActivity
> 的变化来自并行批）；冲突处在每项末尾单独记录，
> 等并行批合入后按记录补一小步即可。

## 1. 静默吞异常加日志

- 查：主代码 `runCatching` 924 处、空 `catch {}` 50 处。
- 改：322 处真静默吞改走 `AppLog.swallowed(tag, e)`
  （60 文件）：空 catch 44 处（改成记日志，仍吞、仍走
  原回退）+ 结果被丢弃的 runCatching 278 处（追加
  `.onFailure { AppLog.swallowed(...) }`，Result 类型
  与回退语义不变）。`swallowed` 同模块+同类+同消息
  60 秒节流一条、重复次数下条带上，防清理类失败
  （关 socket/停播放器）刷满 500 条环形缓冲；消息仍
  过脱敏+限长；OutOfMemoryError 不记；函数永不抛，
  不打断清理/回退路径。
- 剩：① MainActivity 空 catch 6 处（冲突文件，未碰）；
  ② 带回退值的 runCatching 链 463 处
  （getOrNull/getOrDefault/getOrElse/onFailure/
  isSuccess 等）——有回退即有处理，不算静默吞，
  全记日志会把解析探测类正常失败刷进日志，故保留；
  ③ 结果存变量/返回给调用方的 20 处，调用方处理；
  ④ 注释里提到 runCatching 的 12 处非代码；
  ⑤ 注释说明的空 catch 3 处（FileOfficeTools 落副本
  路线、McpStdio 管道收尾/切片等待）是控制流，
  记日志会误报+刷屏，保留；⑥ 避让 4 文件内的
  runCatching 约 151 处未动。

## 2. 全局单例状态持久化防串话

- 查：带可变状态的顶层 object 33 个 + 附件 Holder 3 个。
- 改：新增 `core/SessionScope.kt` 会话作用域——界面
  切对话时 `bind(对话id)`，标识真变了逐个清场已注册
  单例；首次 bind 不清（防丢本会话刚登记的附图）、
  空标识不误清、清场回调抛错只记日志不挡切对话。
  已注册 6 处覆盖 7 个会话级状态：TurnMaterialStore、
  JustUsedTools、附图 Holder、附视频 Holder、
  LamaMaskHolder 框选区、SpokenTape 播报磁带、
  FreefallState 屏幕编号快照。
  - TurnMaterialStore 的 last* 以前永不过期，现加
    2 小时新鲜期（attached 仍 5 分钟），时钟回拨
    不变新鲜；不落盘（结果文本/路径落盘会让陈旧
    素材重启复活+扩大隐私面）。
  - JustUsedTools 持久化：只存工具英文名+会话归属+
    时刻到 lite 偏好，执行成功落盘、选工具前恢复；
    归属对不上/超 30 分钟/坏数据一律丢，不串话。
  - FreshAttachmentHolder / LamaMaskHolder 过期判定
    补下界（时钟回拨不再算新鲜），附图 Holder 补
    `clear()` 与视频版对称。
- 剩/刻意不改：ExternalTaint 污染标记不清场（跨对话
  也该拦外部触发发送/删除，清掉是开后门）；Stop/
  ToolQueue/Idempotency 执行闸门不清；NodeServer/
  BluetoothHub/PluginRegistry 等设备级状态不清；
  TaskLog/TaskLearning/WorkflowPlanStore/Deferred-
  MemoryExtractor/Ap1State/FreefallState 模式类
  本已落盘；CapabilityScanner 本有 5 分钟缓存+
  入参键；AppLog 内存环形是设计（崩溃走 CrashLog）。
- 冲突待接线（MainActivity 一行）：在现有
  `LaunchedEffect(currentChatId)`（约 6581 行）旁加
  `LaunchedEffect(currentChatId) {
  SessionScope.bind(currentChatId) }`。接上前行为与
  以前一致（只靠新鲜期），接上即防串话。

## 3. 裸线程 sleep 改执行器

- 查：避让文件外裸 `Thread {}` 23 处、HandlerThread
  3 处、`Thread.sleep` 全仓 52 处（MainActivity 4 处）。
- 改：23 处全收敛——20 处长驻循环/进程 reader/已确认
  执行改 `AppExecutors.newDaemonThread(name) { }`
  （统一命名/守护/未捕获异常记日志，interrupt/join
  语义与裸线程一致，不进共享池占线程）；2 处一次性
  活改 `AppExecutors.launch`（ApCommand 发唤醒、
  VoiceprintEnroll 声纹录入，均处理队列满被拒：
  放回单飞/busy 标志、恢复待命、明说未执行）；
  1 处 McpStdio 回收调度改 `AppExecutors.newScheduled`。
  新增 `AppExecutors.delay(tag, ms) { }` 延时执行
  入口，替代以后「开线程 sleep 后再做」。
- 剩：sleep 48 处（避让外）全是同步轮询/退避/等界面
  稳定（工具执行、重连退避、长驻循环节拍），改延时
  执行器会破同步返回语义，保留并在此分类说明；
  HandlerThread 3 处保留（2 处一次性回调线程都有
  quitSafely 收尾，1 处全局手势回调线程共享防漏）；
  MainActivity 裸 Thread 2 处（中转轮询、peerChat
  刷新循环）+ sleep 4 处冲突未碰，合入后按
  newDaemonThread 同法改即可。

## 4. WebView 统一安全构造器

- 查：WebView 构造 5 处 + 配置 1 处（PluginWebBridge），
  安全开关各写一份、口径不一：通用浏览器漏关
  allowContentAccess（默认开）、代码插件校验页漏关
  domStorage、多处没关 JS 开窗/多窗口/文件 URL 跨源。
- 改：新增 `core/SafeWebView.kt` 两档基线——
  LOCKED_OFFLINE（代码插件隐藏页×2、代码预览、
  插件桥：断网、禁文件/content/DOM 存储/数据库、
  禁 JS 开窗与多窗口、混合内容全禁、表单不存、
  文件 URL 不跨源、安全浏览开）与 BROWSER
  （通用浏览器：JS+DOM 存储开、文件/content 关、
  混合内容兼容、表单不存）。已迁移构造 4 处 +
  配置 1 处；缩放/UA/Cookie/客户端/下载/数据库
  （通用浏览器原有）等自有设置仍在调用方。
- 剩：MainActivity 内嵌网页 1 处冲突未碰，合入后
  改 `SafeWebView.create(ctx, Profile.BROWSER)`
  并删其手写 javaScriptEnabled/allowFileAccess/
  domStorageEnabled/saveFormData 四行即可
  （顺带补上它漏关的 allowContentAccess）。

## 5. 33 权限盘点遗留清理

- 查：清单 uses-permission 33 项逐项对 API 核；
  其中 10 项代码里搜不到权限名（系统强制类）。
- 改：删真遗留 1 项 `DISABLE_KEYGUARD`（滑掉无密码
  锁屏走 requestDismissKeyguard API 26+，不需要它；
  它只管已废弃的 KeyguardLock）→ 现 32 项。给
  系统强制类权限补防误删注释（ConnectivityManager/
  MulticastLock/前台服务类型/勿扰/Shizuku 等，
  漏声明不编译报错、真机静默失败）。
- 剩：32 项全有真 API 对应，保留。注：库合并清单
  （WorkManager 等）可能再带入权限，未构建无法核
  合并结果，构建时看 merged manifest 再对一遍。

## 6. 打包清本机文件

- 查：树里本机文件 5 个——local.properties（本机 SDK
  路径）、pc/ap2-memory.json（本机记忆，含真实条目，
  此前未被 .gitignore 覆盖，是真泄漏口）、
  pc/clash-core/mihomo-windows-amd64.zip（22MB 离线
  核心）、pc/ap2_pc.lock、pc/ap2_pc.log（陈旧运行
  文件）；__pycache__ 已无。
- 改：删陈旧 lock/log 2 个；根 .gitignore 扩到
  pc 配置/记忆/日志/锁/配对信息、IDE/系统杂文件、
  签名与成品包；pc/.gitignore 补 ap2-memory.json 与
  ap2_pc.lock；新增 `tools/check_package_clean.py`
  打包前检查（手动压包不读 .gitignore，必须用
  `--excludes` 清单逐条排除，未覆盖的本机文件
  直接报错退出 1）。
- 剩：3 个本机文件保留在盘上但已忽略+可排除
  （local.properties 本地构建要用、ap2-memory.json
  是用户数据不删、clash zip 离线构建要用）；
  检查脚本实跑：3 个全「已忽略」，退出 0。

## 验证（未构建）

- 新增单测 `SlimCloseoutTest` 7 项：swallowed 节流、
  SessionScope 首次/切换/空标识、TurnMaterial 过期、
  JustUsed 持久化往返与归属/过期守卫、附件时钟
  回拨、源码扫描锁（裸线程/WebView/空 catch 只许
  白名单）、清单权限审计（32 项+遗留已删）。
- 本机直编真实 AppLog/SessionScope/LogRedact/
  MediaSharedLogic + 断言 harness 实跑 14/14 过
  （Gradle 全量单测未跑：本批不构建，内存与
  规矩都不允许假报；CI 构建时跑全量）。
- 机械改造后复查：空 catch 只剩 MainActivity 6 处、
  裸 Thread 只剩 AppExecutors 工厂与 MainActivity
  2 处、WebView 构造只剩 SafeWebView 与
  MainActivity 1 处；避让 4 文件哈希核过未被本批
  触碰（MainActivity 变化来自并行批）。
- 真机验收：未做（未构建无包）。构建后建议验：
  切对话后附图/上一份不串、重启后刚用工具还在
  短名单、通用浏览器登录与下载、代码插件与预览
  仍断网、唤醒滑掉锁屏、权限页无异常。
