# AP 技术点1-2：静默 catch 清理 + 巨型文件拆分评估（2026-12-23，本地攒批未构建）

> 按序做技术点1（清静默 catch、结构化日志）→技术点2（拆巨型
> 文件、多模块分层评估、落地安全部分）。与并行六隐患批
> （SlimCloseout：单例/裸线程/WebView/权限/打包）避撞：它已铺的
> AppLog.swallowed 与丢弃型 runCatching 不重做，本批补它留给
> 拆分批的 MainActivity/FloatingDot 及全仓剩余真静默。
> 未构建、未推送、未升版、update.json 未动。

## 一、技术点1：静默 catch

### 查（实测，167 个主代码文件）
结构化日志入口已有：`core/AppLog.swallowed(tag, error)`
（内存环形 500 条、LogRedact 脱敏、同类 60 秒节流、绝不抛、
OOM 不记），本批前已用 389 处。本批前分类：

| 类别 | 处数 | 判定 |
|---|---:|---|
| 已记日志的 catch | 103 | 不动 |
| 空/只有注释的 catch (_: | 33 | 真静默，清 |
| 只 return/break 无留痕 catch (_: | 36 | 真静默，清 |
| 命名但不用异常、短回退 | 10 | 静默，清 8（2 处中断控制流留） |
| 结果被丢弃的 runCatching | 67 | 真静默，清 66（崩溃路径 1 处留） |
| 有回退值的 catch (_:（回 false/null/空表等） | 295 | 刻意降级，见下 |
| 命名且把错误给用户/上层 | 86 | 不动 |

### 改（40 个文件，机械等价、行为不变）
- 空 catch 32 + 只跳出 38（含命名无留痕 2）+ 命名静默 8：
  统一改 `catch (apErr: …) { AppLog.swallowed("文件", apErr); 原体 }`，
  原回退/返回一字不变。tag 用文件名，与既有 389 处同惯例。
- 丢弃型 runCatching 69（首扫 66 + 带 `if (…)` 前缀漏网 3）：
  补 `.onFailure { AppLog.swallowed("文件", it) }`。
  FloatingDot 34、MainActivity 17 为大头（六隐患批留给本批的）。
- 三巨型文件内的有回退值 catch (_: 45 处一并清（MainActivity/
  FloatingDot/Store 是本批拆分对象，顺手留痕）；带
  stashBadRaw/saveErrorState 等既有留痕的跳过，拆出的
  StoreCodecs 解析失败在留底之外另记一条。
- 新增 AppLog import 9 个文件。改后 AppLog.swallowed 共 527 处。

### 剩（明说）
- 有回退值 catch (_: 全仓剩 260 处：多为解析默认/能力探测回
  false/坏字段跳过，失败本身有回退语义；全量加日志会把
  500 条环形缓冲刷成解析噪声且与并行批大面积撞文件。
  处置：`TechPoint12Test` 棘轮锁上限 260（只许降），
  以后改到哪块顺手清哪块。getOrNull/getOrDefault 同理未动
  （219/271 处，值回退语义）。
- 有意保留 2 处：AppLog 自身 catch（日志层失败无处可记）、
  CrashLog 崩溃处理里的 runCatching（进程将退、内存日志
  随进程消失，已加注释说明）。中断类 catch 2 处保留
  （InterruptedException 是控制流，恢复中断标志才是正解，
  不在本批顺手改语义）。

## 二、技术点2：巨型文件与多模块分层

### 查
- 三文件都是单类巨型：MainActivity 19,730 行（AppState 内层类
  约 5,515 行、282 处 mutableStateOf）、FloatingDot 3,898 行
  （FloatingDotService）、Store 3,824 行（276 个成员、
  importBackupLocked 单函数约 833 行）。已拆先例：Data/
  DataHistory、BuiltinPlugins、MainActivityRegex、
  FloatingDotLogic、MainStateContract。
- 包依赖实测（import/全限定引用计数）：core↔data（63/6）、
  core↔tools（43/280）、core↔ui（6/89）、tools↔ui（8/24）、
  voice↔ui（3/23）、backup↔tools（3/1）六组环。叶子包只有
  browser/device/local/plugin/sync/bot。

### 多模块分层判定：不拆 Gradle 模块（有意不做）
六组环意味着拆模块先要解环：core 依赖 tools 的工具注册表、
tools 依赖 core 的闸门/日志、ui 与 core/tools/voice 互引。
解环要抽接口层+改数百处引用，收益是构建增量与边界强制，
代价是整仓回归面；与 roadmap 已定「不引入多模块/DI、
巨型文件只顺手拆」一致。叶子包拆模块收益近零（单文件包）。
分层靠包内文件拆分+棘轮测试维持，不上模块。

### 改（安全部分：纯逻辑/独立状态整块外移，同包 internal）
| 新文件 | 行数 | 内容 | 原文件变化 |
|---|---:|---|---|
| ui/MainPureHelpers.kt | 112 | ReplyChunkCache（原 inner class，不捕获 Activity）、httpErrorText、learningJson/parseLearning | MainActivity 19,730→19,635 |
| ui/FloatingTaskNotification.kt | 127 | 任务记账状态+后台常驻通知整块（原 companion），labelFor 纯判定抽出，停止钮刷新走回调 | FloatingDot 3,898→3,802 |
| data/StoreCodecs.kt | 132 | inferProfileName、对话页/历史/工作页 JSON 编解码、taskLogLines、capJsonStrings；坏数据留底以 onBadRaw 回调回 Store | Store 3,824→3,712 |
| ui/FloatingDotLogic.kt（追加） | +18 | floatingBubbleBg（dp 换算回调传入） | 同上 |

调用处不改名（同包 internal）；FloatingDotService.reportTaskState
对外签名不变、只留委托+刷新回调；ACTION_STOP_TASK 单一来源
改指 FloatingTaskNotification 常量。表达式原文未动，
仅可见性 private→internal 与上述回调参数。

### 剩（不硬拆，明说耦合）
- MainActivity：AppState/settingsMid/dialogContent/streamChat
  与 Compose 槽位顺序、launcher 注册时机、停止代次强耦合
  （见 refactor-step2-3-assessment.md），整块搬文件只能真机
  暴露错位。以后改哪块拆哪块，一次一个弹窗/设置区块。
- FloatingDot：面板/唤醒窗/通话窗构建与 WindowManager 几何、
  handler、recognizer 生命周期同体；startListening 约 343 行
  是状态机本体，不拆。
- Store：其余成员多碰 sp/进程级锁/缓存（profileLock/dataLock/
  memoryLock 等 companion 状态），importBackupLocked 833 行
  是备份导入事务本体，拆它等于重接锁序，单独一版再说。
- 棘轮：TechPoint12Test 锁三文件行数上限（19,700/3,850/
  3,760），只许变短。

## 三、验证（不假报）
- 新增 TechPoint12Test 7 项：空 catch 清零+棘轮、巨型行数
  棘轮、httpErrorText 文案/脱敏、学习记录往返、切段缓存
  复用、StoreCodecs 纯逻辑、通知文案判定。
- 本机独立桩编译实跑：真实新文件+AppLog/LogRedact/HostGuard/
  Data/DataHistory 等 + 同签名桩（InternalIntent/TaskLearning/
  MainActivity/FloatingDotService/replyChunksStatic 原文），
  Kotlin 编译器直编通过（仅 1 处既有 addAction 弃用警告）；
  7 项中 5 项实跑过。2 项（学习往返/StoreCodecs）需真
  org.json，本机无此 jar（android.jar 只是桩），只做到
  编译验证，实跑等 CI 的 testImplementation org.json。
  桩编译还抓出并已修 parseHistory 抽取少一行花括号。
- 全量 Gradle 单测/lint/截图：未构建，按攒批规矩等用户点头
  后 CI 跑。真机验收 0 项。界面无视觉改动、无新入口、
  无文案变化；日志只进内存 AppLog，不上屏、不落盘。
