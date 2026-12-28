# AP 电脑端 v2.1（照预览图重做界面 + 修问题）

界面：左侧栏新对话/最近对话（可滚动、可删）/底部长期记忆·手机连接·设置，
顶部模型胶囊，气泡对话，底部圆角输入框；设置页左分类右卡片
（模型/记忆/工具/外观/关于）；模型一行一卡片带能力胶囊；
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

## 手机连接
电脑端已开局域网接口（端口 18766）：手机 AP 对接后，
在手机里输连接页的 6 位配对码（5 分钟有效）完成配对，
之后可同步对话/记忆、手机遥控电脑执行（付款仍需手机确认）。
二维码是占位图，扫码待手机端对接，先用配对码。
手机端还没对接前，状态显示未连接，不假报已连通。
手机遥控执行端旧版 v1.6（AP2-PC.exe）仍可同时开。

## 用法
双击 启动电脑端.bat（需 Python 3.8+，勾选 Add to PATH），
首次在设置 → 模型里填密钥。

## 打包 exe
仓库 CI（PC Build）自动打包 dist/AP2-PC.exe，入口 ap2_pc.py。

注：2026-12-28 按用户要求，电脑端入口覆盖为 v2.1 界面版；
旧协议/Clash 模块文件保留在仓库，未删。

## 手机-PC 协议
protocol.json 是唯一真源。手机遥控 kind 全表：ping batch status capabilities help list file-get open reveal clipboard-get clipboard-set clipboard-image processes process-info screenshot download file-put volume brightness media notify type-text key mouse window-list kill-process sysinfo disk battery network wifi net-ping uptime shutdown restart shutdown-cancel lock sleep file-search file-hash dir-size recent-files zip unzip mkdir rename copy-file trash-file services service-control delete-file wake shell ui-tree ui-click ui-set-text ui-read browser-open browser-search browser-fetch voice-command voice-wake-status screenshot-translate memory-put memory-get memory-list plugin-list plugin-run model-config-export model-config-import voice-call-start voice-call-stop voice-call-status voice-speak clash
v2.1 界面版暂只真支持 ping/status/help/capabilities，其余 kind 如实返回暂不支持，旧模块保留在仓库。
