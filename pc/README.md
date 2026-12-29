# AP 电脑端 v2.7（桌面遥控、后台运行与增量更新）

界面：左侧栏新对话/最近对话（可滚动、可删）/底部长期记忆·手机连接·设置，
顶部模型胶囊，气泡对话，底部圆角输入框；设置页左分类右卡片
（模型/记忆/工具/Clash/外观/关于）；模型一行一卡片带能力胶囊；
手机连接页（状态、配对码、同步开关、遥控开关、断开）。
浅灰蓝背景、白卡、靛蓝主色。深色主题在设置里切，重启生效。

功能：侧栏对话、模型设置（智谱/DeepSeek/硅基/OpenAI/自定义）、
长期记忆、联网搜索（必应优先、失败自动换 DuckDuckGo）、打开网页、
GitHub 今日热门、文件列/读/写、电脑状态。流式逐字显示，
发送中按钮禁用防重复发。模型是主工具辅助，结果简短过程不上屏，
追问承接上下文。付款类操作执行前弹确认。

密钥：Windows 上用系统 DPAPI 加密存本机 ap_pc_config.json，不明文；
其它系统本地混淆兜底。文件写入系统目录会拦下提示防误伤；
云服务器内部地址不打开。其余不设多余限制。

## 手机连接与遥控
界面启动自动开手机遥控：局域网直连（端口 8765，连接页显示
局域网地址+16 位连接码，手机 AP 设备空间填同一个）、
点对点打洞、云端加密队列中转（配齐中转仓库/令牌后自动开，
没配时连接页如实显示只走局域网）。protocol.json 78 种 kind
全部接回旧执行层真执行（文件/进程/截图/音量/键鼠/窗口/
服务/浏览器/语音/记忆/插件/Clash 等），14 种确认类与危险
shell 词必须手机确认后才执行，付款类仍需手机确认。
兼容配对/遥控接口（端口 18766）：6 位配对码（5 分钟有效）配对后可执行旧版遥控请求；旧 `/sync` 写接口已停用，不再接受整表覆盖电脑记忆。
命令行：--remote 只跑遥控常驻，--clash Clash 设置，
--rotate-pair-code / --rotate-secret 轮换连接码/中转密钥。

## 内置 Clash
设置 → Clash：状态、订阅链接保存并更新（只存本机）、
本地导入、启动/停止、更新订阅、测连通。系统代理开关固定显示在
代理状态行旁，开启前检查 Clash 已运行，关闭时恢复开启前保存的
Windows 原代理设置。核心随 exe 内置，离线解包。

## 后台与远程桌面
支持最小化、系统托盘、迷你悬浮图标，以及彻底隐藏模式。
设置 → 后台可查看快捷键与使用说明：Ctrl+Alt+Shift+A。
彻底隐藏后窗口、任务栏入口、托盘图标和迷你图标均收起，
AP 后台服务继续运行；再次按同一快捷键恢复窗口。
隐藏时会显式移除系统托盘图标并等待托盘消息线程退出。
若全局快捷键注册失败，会阻止彻底隐藏，避免窗口无法找回。
远程桌面优先尝试 MSS 采集，失败回退 Pillow；采集暂时失败时
保持视频流并重试，不把旧帧伪装成实时画面。显示器息屏后能否
持续采集仍受 Windows 显示驱动/显示输出状态影响，需实际设备验证。
电脑端支持检查更新、校验增量包并在失败时回退整包更新。

## 用法
双击 启动电脑端.bat（需 Python 3.8+，勾选 Add to PATH），
首次在设置 → 模型里填密钥。

## 打包 exe
仓库 CI（PC Build）自动打包 dist/AP2-PC.exe，入口 ap2_pc.py。

注：2026-12-28 v2.1 界面版覆盖入口后，v2.2 把旧遥控执行层
（ap2_handlers/ap2_transport/clash_pc）接回新界面，78 种 kind
全部分发到旧实现，不再返回暂不支持。

## 手机-PC 协议
protocol.json 是唯一真源。手机遥控 kind 全表：ping batch status capabilities help list file-get open reveal clipboard-get clipboard-set clipboard-image processes process-info screenshot download file-put volume brightness media notify type-text key mouse window-list kill-process sysinfo disk battery network wifi net-ping uptime shutdown restart shutdown-cancel lock sleep file-search file-hash dir-size recent-files zip unzip mkdir rename copy-file trash-file services service-control delete-file wake agent-chat shell ui-tree ui-click ui-set-text ui-read browser-open browser-search browser-fetch voice-command voice-wake-status screenshot-translate memory-put memory-get memory-list plugin-list plugin-run model-config-export model-config-import voice-call-start voice-call-stop voice-call-status voice-speak clash
v2.2 全部 76 种 kind 已接回执行层；平台/工具不支持的 kind（如非 Windows 的 ui-*）如实报错，不假报成功。

设备对话：手机 PC 对话页的普通文字使用 `agent-chat`，由电脑端已配置的 AP 模型和工具代理处理；`agent-chat-confirm` 是绑定原操作的手机一次性确认，`agent-chat-cancel` 按原 requestId 停止后续模型/工具步骤；明确的 `shell` 命令仍走原有确认闸门。设备会话独立保存，不混入桌面当前聊天。