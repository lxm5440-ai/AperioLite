# Muse 直接操控 AP：结构化指令通道（ap-command）

目标：Muse 不发自然语言等 AP 本机模型思考，直接发结构化指令
（工具英文名 + 参数），AP 收到就执行真工具并回执。速度来自
跳过本机模型一轮，工具执行本身走 AP 现有同一套闸门，不放宽。

## 通道

主通道 Altare 长轮询中转 `https://ap-relay.go.altare.global`
（2026-12-21 接入，本地未构建）：Muse POST /cmd，AP
`core/RelayClient.kt` GET /poll?timeout=25 长轮询秒收，
指令进收件箱走同一执行层，终局回执 POST /receipt 直推，
Muse 长轮询等回执。鉴权配对密钥 HMAC-SHA256 签名
（METHOD\nPATH\nTS\nNONCE\nBODY，三方同算法），密钥不发出；
中转见指令明文（HTTPS 反代），指令不放密钥类参数。
兜底通道 Muse 中转加密队列 `ap2-muse-queue.enc`（粘贴配对码
配对的 secret 加密，见 docs/muse-relay-backup.md）：中转发不出
或宽限（默认 30 秒，AP2_RELAY_GRACE 可调）内没回执，
ap_command.py 同 id 落队列，AP 同 id 只执行一次不重复办。
AP2_RELAY=0 只走队列。Muse 侧发送脚本：`tools/ap_command.py`
（send/batch/wait/list），配对信息读
`~/.config/ap2-relay/pairing.json`，密钥不打印不进指令。
注意：出站代理拦默认 Python-urllib UA（403），脚本已带
AP2-Relay UA；反代偶发截断响应，脚本容错读、AP 侧重试+
中转重投兜底。

AP 侧收指令三处（任一活着即可，执行有全局防重入）：
主界面中转轮询、悬浮球服务、唤醒服务（后两处后台 15 秒
一轮拉取，有待执行指令 2 秒一轮）。进程被系统杀掉就收不到，
下次打开 AP/服务恢复后过期指令不会补执行（见防重放）。

## 指令格式（队列任务）

单件：

```json
{"id":"cmd-<uuid>","type":"ap-command","v":1,
 "status":"待 AP 执行","at":<ms>,"expiresAt":<ms>,
 "tool":"open_app","args":{"app":"微信"},
 "text":"直控指令：open_app"}
```

批量（件数不限，防失控顶 200 件，顺序执行逐件回执，默认一件失败停后面的，
`stopOnError:false` 则继续）：

```json
{"id":"cmd-<uuid>","type":"ap-command","v":1,
 "status":"待 AP 执行","at":<ms>,"expiresAt":<ms>,
 "commands":[{"tool":"screen","args":{"action":"read"}},
             {"tool":"datetime","args":{"text":"现在几点"}}],
 "text":"直控指令：批量 2 件"}
```

- `args` 是工具参数 JSON，与模型 tool_calls 的 arguments
  同形状，AP 用 `toolFromModelCall` 同一解析转直达文本；
  也可给 `text` 直达文本代替 args。`params` 是 `args` 的
  兼容别名，单件与批量同一认法（发送端与 AP 端都认），
  正式写法仍用 `args`。各工具参数形状见
  docs/ap-command-catalog.md（浏览器类是结构化参数，
  不是通用 text）。
- 工具名用英文名（nameEn），核心 5 件 + 全部已启用插件工具，
  与聊天里模型能调的是同一份清单、同一开关（用户关的插件
  指令也调不了，不绕开关）。

## 执行与回执

AP 执行前先落盘 `status:"已收到"` + `receivedAt`，逐件走
`gateDecision` 闸门 + `runToolSafely`（停止令牌、串行锁、
假成功拦截全在），每件回执落盘一次。终局状态五种：

| status | 含义 |
|---|---|
| 已执行 | 全部件成功 |
| 执行失败 | 有件失败/格式不对/结果未知 |
| 需确认 | 支付/购买类，未执行，已在手机弹出确认框（后台发高优先通知点开弹窗）；用户点执行后状态更新为已执行/执行失败并回推终局回执，取消/10分钟超时保持需确认并在回执明说 |
| 已拒绝 | 禁止级操作，未执行 |
| 已过期 | 超过有效期，未执行 |

回执写回同一任务：`result` 中文摘要（共几件/执行几件/
成功几件 + 逐件 ✓/✕），`receipts` 数组逐件
`{index,tool,ok,text,durationMs,startedAt}`，
`finishedAt` 完成时间。Muse 读回执确认，不靠猜；
`tools/ap_command.py send ... --wait 秒` 直接等回执打印。

## 安全规矩（与用户定死的一致）

- 除支付/购买外不确认直接执行；支付类回「需确认」并真
  送达确认（落盘待确认、前台弹窗、后台通知+全屏拉起），
  用户点执行才真办，指令自带 `[已确认付款]` 标记先剥掉
  再判闸，防绕过。
- 禁止级（毁系统等 Risk.BLOCK）直接拒绝。
- 用户点停止：后续件不再执行，回执明说未执行。
- 防重放：`expiresAt` 默认发出后 10 分钟、封顶 60 分钟，
  过期不执行；同 id 只执行一次，执行中崩溃/重启后判
  「结果未知」不重复跑（防删文件跑两遍）。
- 队列本身 AES-GCM 加密，只有配对的 Muse 和手机能发；
  指令不带任何密钥。

## 已知边界（明说，不假装）

- AP 进程被杀/手机关机/没网时指令不执行，过期作废，
  Muse 侧等回执超时会明说。
- 确认框 10 分钟过期；通知权限关着且 AP 在后台时只能
  打开 AP 看确认框（回执会明说通知没发出去）。
- 回执文本逐件截 4000 字、摘要截 8000 字；大结果
  （长文件内容）会被截断并在工具原文里明说。
- 真机未验收：装机后先发只读指令验通路
  （`datetime`、`screen` 读屏），再验动作类与批量。
