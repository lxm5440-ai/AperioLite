# AP 评审重架构第二三步评估（2026-12-23，本地攒批未构建）

> 范围：第二步 MainActivity 拆分、第三步 ToolPipeline 统一管道。
> 结论先行：**大拆分不硬拆**（与 `docs/roadmap.md` 已定规矩一致：
> 巨型文件只顺手拆、不单独立项全拆、不引入 DI/多模块/Navigation/
> Room 全量迁移）。本批只做能安全做的：状态契约抽纯逻辑并接回
> 现有字段、管道骨架统一入口接现有执行层，行为不变、带单测。

## 一、现状实测（不是印象）

| 对象 | 实测 | 说明 |
|---|---:|---|
| `ui/MainActivity.kt` | 19,718 行 | App 本体已只剩调用；状态在 AppState 内层类 |
| AppState 内层类 | 约 5,515 行 | 直接捕获 Activity、Store、Speaker、launcher |
| `mutableStateOf` | 282 处 | 状态与界面同文件同生命周期 |
| `s.` 引用 | 约 745 处 | 五大区块函数都靠传 AppState 取状态 |
| settingsMid | 约 2,871 行 | 设置中段，与 AppState 字段强耦合 |
| dialogContent | 约 2,731 行 | 全部弹窗，含待确认/模型/插件等 |
| settingsContent | 约 1,555 行 | 设置页骨架 |
| streamChat | 约 1,169 行 | 流式聊天+工具回退，捕获 store/状态/回调 |
| initLaunchersAndEffects | 约 972 行 | launcher/effect 注册，remember 槽位顺序敏感 |
| mainRoot | 约 862 行 | 主界面骨架 |
| `tools/Tools.kt` | 2,497 行 | Tool 接口+闸门+runToolSafely 执行层 |
| `tools/ToolQueue.kt` | 642 行 | 多工具队列+确认暂停+汇总 |

执行层其实已经统一：单件全走 `runToolSafely`（禁止/可用/停止/
恢复门闩/串行锁/幂等/熔断/回执都在里面），多件全走
`runToolQueueSequential`（上限 8/支付与注入确认暂停/防绕圈/
汇总）。散的是调用方入口：主界面、悬浮球/唤醒、直控、工作流
共 13 处直连两个函数。

## 二、第二步：MainActivity 拆分评估

### 不硬拆的部分及风险（明说）

1. **AppState 整块搬出**：它是 `private inner class`，成员函数
   直接用 `this@MainActivity`、`runOnUiThread`、launcher lateinit、
   静态回调精确注销。搬成独立类要先把 Activity 依赖逐个改成
   构造参数/回调，5,515 行里任何一处漏改都是真机才暴露的
   状态不刷新/回调误清/旋转丢状态，单测覆盖不到 Compose
   重组与生命周期。收益只是文件变短，用户感知为零。
2. **settingsMid/dialogContent/settingsContent 整块搬文件**：
   三者合计约 7,157 行、共用 AppState 约 745 处 `s.` 引用，
   且 Compose 槽位顺序、launcher 注册时机（initLaunchersAndEffects
   注释明说顺序与原 App 一致）一旦动错，界面错位/状态串位
   只能真机发现；本机无真机、截图测试也覆盖不全设置深层页。
3. **streamChat 搬出**：捕获 store、流式状态、停止代次、工具
   回退与回调，搬动等于重接整条聊天链路，与「追问承接/内部
   过程不上屏」等刚修好的行为同区，回归面最大。
4. **上 ViewModel/DI/Navigation**：roadmap 已明确不做，理由不变
   （大重构收益低风险高）；本评估不重提。

### 本批安全落地的：状态契约

新增 `ui/MainStateContract.kt`（112 行，零 Android/Compose 依赖），
只抽纯规则并真接回现有字段，不是空架子：

- `MainZone` 枚举替分区字符串：35 处引用改枚举，保存格式仍是
  `chat`/`work`，旧保存值照常认；认不出的保存值保持当前区不乱跳。
- `PendingConfirmReason` 枚举替确认原因字符串：队列回调协议
  仍传字符串，进界面状态时收口；认不出的按付款类，与旧判定一致，
  不新增确认种类、不多弹确认。
- `StreamingState` 快照+开始/清除转移：三个 mutableState 字段
  **不合并**（逐片只改 text 时只有最后气泡重组，合并会扩大
  重组范围变卡），只把判定（回复正文 vs 工具进度 vs 语音草稿）
  收口一处。
- `MainStateContract.supplementRoute`：忙时补充去向判定与旧
  内联逻辑逐字等价（流式回复/正在想/选工具/汇总才打断合并，
  工具进度走排队合并）。
- `MainStateContract.statusText`：顶栏状态优先级一处算。

### 以后顺手拆的顺序（改哪块拆哪块，不单独立项）

1. 改设置某区块时，把该区块抽独立文件，状态仍传 AppState
   （或只传它用到的字段+回调），抽完跑截图测试+真机看该页。
2. 改弹窗时同理，一次一个弹窗，不整包 dialogContent。
3. 新状态先加进 MainStateContract 契约再接字段，不再新增
   裸字符串状态。
4. streamChat/AppState 最后动，且必须单独一版、真机全链路
   验收（聊天/工具/追问/停止/补充合并）后才算拆完。

## 三、第三步：ToolPipeline 统一管道

新增 `tools/ToolPipeline.kt`（130 行），定位是**统一入口+
计划/计数收口**，不是新闸门：

- `runSingle/runQueue` 参数与 `runToolSafely/runToolQueueSequential`
  逐项对齐、原样转发：不加工参数、不改结果、不吞异常，
  闸门顺序与文案一字不改。
- 13 处外部调用全改走管道：主界面 7（通话单件/队列、直达、
  单件、队列、流式回退 2）、悬浮球/唤醒 3、直控 ApCommand 2、
  工作流 1。管道内部与队列内部仍直连执行层（队列每件走
  runToolSafely 不变），无递归、无双重闸门。
- `planQueue` 收口队列计划（上限截断/超额/进度总数），
  ToolQueue 真用它，删掉内联重复算法，确认续跑不重新计数
  的语义不变。
- `counts/classify` 收口结果计数与定性（说明行不算成败；
  暂停>中断>有失败>全完成），主界面队列汇总真用 counts。

明确不做（用户 2026-12-23 定死：工具是辅助、模型是主）：
管道不选工具、不抢答、不塞工具清单、不新增确认、不决定
模型用不用工具。决定仍归模型/直达路由，管道只在决定之后
把执行送进现有闸门。

残留（本批不动、明说）：流式回退两处仍现领 `Stop.token()`
（旧语义，防不住排队复活但那是直达回退的既有取舍）；改它
属于行为变更，要单独评估不在重构批里顺手改。已弃用的
无 token 版 `runToolSafely` 保留兼容，无外部调用。

## 四、单测报告

新增 `RefactorContractPipelineTest` 16 项，覆盖：分区保存
往返/未知值不乱跳、确认原因收口、流式开始/清除/正文判定、
补充路由三分支、状态文案优先级、队列计划上限/超额/总数/
空队列/负数防御、计数排除说明行、定性优先级、单件与队列
转发参数逐项原样、异常不吞。

- 独立桩编译实跑：**16/16 过**（真实 MainStateContract+
  ToolPipeline+测试文件，Android Context/执行层类型用同签名
  桩，Kotlin 编译器直编+JUnit 实跑）。这是本机既有兜底法
  （见 build-errors：沙箱 Gradle daemon 起不来，空项目同样复现）。
- 全量 Gradle `testDebugUnitTest`：本机 daemon 仍起不来，
  **没跑成，不假报**；构建批由 CI 跑全量单测+lint+截图。
- 真机验收：未构建未装机，0 项。行为等价靠契约单测+转发
  单测锁死，界面无视觉改动（无新入口、无文案变化）。

## 五、改动清单（攒批，未构建未推送未升版）

- 新增：`ui/MainStateContract.kt`、`tools/ToolPipeline.kt`、
  `RefactorContractPipelineTest.kt`、本评估文档。
- 修改：`MainActivity.kt`（分区/确认原因枚举、流式契约、
  补充路由、状态文案、队列计数、7 处管道入口）、
  `FloatingDot.kt`（3 处管道入口）、`ApCommand.kt`（2 处）、
  `WorkflowTools.kt`（1 处）、`ToolQueue.kt`（计划收口）。
- 未动：闸门判定、确认种类、工具清单、模型路由、版本号、
  update.json、已删功能（天气/闹钟/口腔/Tailscale/角色卡
  均未加回）。
