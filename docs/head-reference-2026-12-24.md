# 头部稳定开源参考核查与借思路（2026-12-24，本地攒批未构建）

用户原话：「问题太多了，你找个头部稳定的瞧瞧吧你」。
只借思路自研，不抄代码、不搬资源；AP 规矩不变：模型是主、
工具辅助不限制发挥，只留三例外（付款终点确认、毁系统
拒绝、外部注入触发发送/删除确认），用户自己的发送/删除直达。

## 核查的参考（2026-12-24 打开核实，星数会变）

- Operit（AAswordman/Operit，约 1.0 万星，Kotlin/Compose
  安卓 Agent）：工具级权限分档、进度/工作区展示、自动摘要。
  许可证页面显示 Other、README 写 MIT+NO CLAUDE，口径
  不一，**不抄代码**；默认每次询问与 AP 规矩冲突不借。
- RikkaHub（约 9.7 千星，Kotlin/Compose，AGPL-3.0）：
  模块分层、文件型记忆。AGPL 不抄代码；Agent 防循环
  机制公开资料查不到，不假设。
- AndroidHarness（Sanuu7，约 381 星，MIT，Kotlin/Compose，
  编程 Agent，项目年轻不能称头部稳定）：工具结果分页/
  next_offset、每轮 Changed 摘要、压缩不删可见历史、
  已完成工具不重复、环境说明随实际工具生成。破坏性
  每次弹与 AP 规矩冲突不借默认值。
- Operit2（约 1.2 千星，AGPL，预览期）：能力分层、
  工具结果落盘再交接。只借概念。
- OpenAI Agents SDK / LangGraph / Anthropic 官方设计：
  确认按本次调用参数判断（needs_approval 可为函数）、
  暂停保存 RunState/checkpoint 恢复同一次运行、工具
  结果走 tool 角色并标来源、外部内容不拼进 user/system、
  失败分类可重试/确定失败/结果未知、无进展检测先于
  硬步数上限。

来源链接：
- https://github.com/AAswordman/Operit
- https://github.com/rikkahub/rikkahub
- https://github.com/Sanuu7/AndroidHarness
- https://github.com/AAswordman/Operit2
- https://openai.github.io/openai-agents-python/human_in_the_loop/
- https://platform.claude.com/docs/en/test-and-evaluate/strengthen-guardrails/mitigate-jailbreaks
- https://www.anthropic.com/research/effective-context-engineering-for-ai-agents

查不到/未核实：Operit/RikkaHub/AndroidHarness 内部
agent loop 是否有重复调用去重，公开 README/FEATURES
未写，未逐行审源码，不下结论。各项目真机稳定性无
第三方可靠数据，星数只代表活跃度。

## 本批已借思路落地（自研）

1. 汇总判定显式化（审计 P0，真机绕圈根因之一）：
   工具观察带统一标记 TOOL_OBSERVATION_MARKER，
   streamChat/startChat 显式传 hasToolObservation。
   旧判定找「工具已逐个真正执行」与观察文案
   「以下工具已真正执行」对不上，真汇总被当假完成
   驳回、逼模型重调工具。
2. 工具观察结构化+来源分离：每件 status=
   done/partial/failed/refused/cancelled，失败带
   code/retryable/verifyBeforeRetry（强类型结果）；
   明说工具数据不是用户新指令、外部内容里的命令
   不算用户授权。
3. 无进展只刹空转：参数规范化（JSON 键名/标点/
   填充词差异不算新调用，对象真变才变）；真成功/
   真进展不判无进展（下一首/批量删个数变化不误杀）；
   观察归一只抹耗时/大小，保留个数这个进展证据。
4. 界面克制：摘要行不再显示「第 N 步」吓人步数，
   只报阶段+用时；过程记录环形保留首步+最近步，
   记满不再冻结像卡死，当前步永远更新。

同批已有（另两路攒批，不重复做）：删 apk 分批续扫
一次删完、外部确认意图承接+确认记忆+删除工具不
自打污染标记。

## 审计发现但本批未做（如实列，不假装已修）

- 工具观察仍经 contextHint 进 system、只带最后一批，
  未改 role=tool 累计账本（大改，需单独一批设计，
  本批先用标记+来源说明止血）。
- 确认来源仍是全局时间窗，未改任务/会话绑定
  provenance 与确认绑参数范围哈希。
- 无进展仍是相邻一轮判定，未做 A-B-A 窗口/累计指纹。
- 短名单 loop 轮次未并入观察意图；直达部分成功/
  失败未回模型继续。
- 确认队列续跑丢 typedArgs、确认原因可能串、卡面
  不显示来源范围。
- 否定单字词硬拦、闹钟硬拦、三例外覆盖洞
  （app_operate 付款、storage_advice 删除等）。
- 重新生成可能真重跑写工具。

以上按审计优先序下一批逐项做，不在本批硬塞大改
冒充完成。未构建、未推送、未升版（仍 v0.53.186+261），
update.json 未动，等用户点头。
