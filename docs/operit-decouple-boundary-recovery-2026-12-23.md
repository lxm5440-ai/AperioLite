# 借 Operit2 思路三件套（2026-12-23，本地攒批未构建）

> 范围：核心与界面解耦、统一权限边界、跨设备任务
> 恢复。只借思路自研，不换栈、不搬 Operit2 代码、
> 不引入 DI/多模块/Navigation/Room（roadmap 已定）。
> 未构建、未推送、未升版（仍 0.53.179+254）。
> 并行批在改 MainActivity/FloatingDot/Tools/
> ToolQueue/CodePlugins/Store，本批未碰这 6 个
> 热文件（哈希核过未变）；待接线处在每节末尾
> 单独记录，等界面批合入后补一小步即可。

## 1 核心与界面解耦：core/UiBridge.kt（新，约 230 行）

- 查：core 反向 import ui/voice 共 2 文件
  （PermissionGuard 引悬浮/唤醒服务类、
  CallScreenCapture 引悬浮服务）；voice 引
  ui.MainActivity 共 5 处（类+唤醒附加键）。
  核心与界面实现绑死，改界面类名连核心一起动。
- 改：跨层约定收口 core 一处——附加键/动作/
  组件类名常量（取值与旧代码逐字相同，协议
  不变）、类名 Intent 拉服务、探活（钩子自报
  优先，没钩子查系统本应用服务）、活实例钩子
  注册表（藏窗截屏/唤醒胶囊四能力）。
  已接线：PermissionGuard 拉回悬浮/唤醒改走
  UiBridge（删 ui+voice 两 import）；WakeService
  5 处主界面引用改走 UiBridge（删 MainActivity
  import）。core→ui 边 2 文件降到 1 文件。
- 剩/待接线（明说）：CallScreenCapture 仍直引
  FloatingDotService.withOverlayHidden——切桥
  必须与钩子注册同批做，否则窗开着截屏会截到
  胶囊（降级）。注册只需界面批在
  FloatingDotService 启动/销毁各加一行
  registerHooks/clearHooks，CallScreenCapture
  换一行 UiBridge.withOverlayHidden。WakeService
  引 FloatingDotService 的 8 处胶囊直达同理，
  钩子注册后可换 UiBridge.wakeCommandFinal 等
  （动作 Intent 兜底已备，但胶囊实时文字靠
  静态字段，注册前不切、防丢 partial）。

## 2 统一权限边界：core/PermissionBoundary.kt（新，约 130 行）

- 查：裁决散在工具闸门（ModelFirstGate 三例外）、
  直控远程、外部污染、工作流无人值守白名单、
  插件宿主、局域网签名，各写一套 if 靠注释对齐。
- 改：统一裁决入口 = 请求来源（用户直达/模型/
  外部内容/远程设备/插件/无人值守）× 事实
  （毁系统/付款终点/发送删除/用户已要求/已确认/
  扣费/无害）→ 放行/确认/拒绝+原因。三例外原样
  由 ModelFirstGate 裁决，不新增门槛：用户自己
  的发送/删除一律放行。来源差异只收口既有行为：
  无人值守没人点确认，付款/扣费/发送删除拒绝
  跳过、只放无害；远程付款确认只认本机回路。
  已接线：ApCommand 两处闸门（新指令裁决、
  用户确认后复核，确认免付款不免毁系统）改走
  本裁决，事实用 tool.safe().risk + 付款关键词
  真判定，与旧 gateDecision 逐项等价。
- 剩/未接线（明说）：主界面/悬浮窗模型队列仍走
  gateDecisionWithReason（热文件并行批在改，
  接线只换裁决入口、事实组装不变）；工作流
  白名单本体仍在 WorkflowTools（本裁决认它给的
  harmless 事实）；插件宿主在 CodePlugins 热
  文件未动；局域网签名是身份认证不混进裁决。

## 3 跨设备任务恢复：core/TaskRecovery.kt（新，约 130 行）

- 查：同一套状态词四处各写清单——ApCommand
  状态常量、MuseRelay 合并/已确认/终局三份
  字面量、PcRelay「待电脑处理」、NodeServer/
  DeviceLink「待处理」。清单对不齐就是这边算
  终局、那边当待办重跑，重复执行出在这里。
- 改：状态标签/终局/已确认口径/合并打分/恢复
  裁决收口一处，标签取值与线上协议逐字相同。
  终局不含「已收到」、已确认含，差一位是旧
  有意口径（裁剪队列不裁等回执的），单测锁死。
  恢复裁决：终局不动、已收到超时判结果未知
  永不重跑、刚收到先不动防并发、过期不执行、
  待执行续跑。已接线：ApCommand 状态常量改认
  本定义、classify 恢复判定改走 recoveryOf
  （终局口径传直控自己的 TERMINAL，等价）；
  MuseRelay 合并打分/已确认/终局三处清单改认
  本定义，权重逐项等价。
- 剩/未接线（明说）：PcRelay/NodeServer/
  DeviceLink 写入处状态词未换（与各自超时文案
  绑在一起，换词连文案一起验，留电脑/节点批；
  待执行别名表已登记三词供认领）；对话同步
  传输仍未接（ChatSync 只有合并判定、入口
  未开放，不冒充能同步）。

## 4 验证（不假报）

- 新增 OperitDecoupleBoundaryRecoveryTest 11 项：
  契约常量旧值、钩子注册/注销/兜底、边界与
  ModelFirstGate 全表等价、用户直达不设门、
  外部发送删除确认、无人值守只放无害、协议词
  旧值、终局/已确认差一位、合并打分旧权重、
  恢复裁决不重跑未知。
- 本机桩编译实跑：三新文件（UiBridge 对
  android.jar 编译）+ 等价对照 harness 27 项
  全过。ModelFirstGate/AppLog 用同签名桩，
  是本机既有兜底法。
- 稳定性门禁 check_stability.py 通过，存量计数
  未增（emptyCatch 0 / silentCatch 237 /
  directToolRun 0 / bareThread 3 /
  litePrefsOutsideStore 26，与基线一致）。
- 全量 Gradle 单测/lint/截图：本机 daemon 起
  不来，没跑成，不假报；构建批由 CI 跑。
- 真机验收：未构建未装机，0 项。装机验：重启/
  覆盖装后悬浮云朵与唤醒按原开关拉回、喊唤醒
  进主界面听一句/带指令直达、直控发只读指令
  看回执、直控付款类弹确认且点执行真办、
  中转队列旧任务状态不串。

## 5 改动清单

- 新增：core/UiBridge.kt、core/PermissionBoundary.kt、
  core/TaskRecovery.kt、OperitDecoupleBoundaryRecoveryTest.kt、
  本文档。
- 修改：core/PermissionGuard.kt（拉服务走桥）、
  voice/WakeService.kt（主界面引用走桥）、
  core/ApCommand.kt（状态认 TaskRecovery、闸门
  走 PermissionBoundary、恢复走 recoveryOf）、
  core/MuseRelay.kt（三处状态清单认 TaskRecovery）。
- 未动：版本号、update.json、闸门三例外口径、
  协议状态词取值、工具清单/模型路由（工具辅助
  模型是主不变）、已删功能（天气/闹钟/口腔/
  Tailscale/角色卡均未加回）、6 个并行热文件。
