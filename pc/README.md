# AP2 电脑端（v1.6）

家里电脑开着这个程序，出门在外也能用 AP2 操控：发命令、看状态、管文件、调音量/亮度、弹通知、
查进程/服务/WiFi、算文件哈希、看哪个文件夹占地方。
不用 VPN、不用端口映射、不用 Tailscale，全免费。

## 速度分级（自动选，界面显示当前路线和延迟）

1. 同一网络：局域网直连（HTTP 8765），最快
2. 不同网络：先点对点打洞直连（UDP），通了走直连
3. 打洞失败：自动切云端中转加密队列（GitHub 私有仓库，AES-GCM 密文）；
   自适应轮询闲时 2 秒、刚执行过命令后 60 秒内 1 秒，ETag 条件请求
   命中 304 不计 GitHub 限额（旧版固定 5 秒）

通没通以实测为准，不假装直连成功。

## 使用

1. 电脑装 Python 3.8+（直达 https://www.python.org/downloads/ ，勾选 Add to PATH）
2. 双击 `启动电脑端.bat`（自动检查 Python 和必需库，缺了给中文安装命令）。
   更新电脑端要整包替换：ap2_pc.py 与 ap2_protocol.py、ap2_handlers.py、
   ap2_transport.py、protocol.json 必须同目录，只拷单个 ap2_pc.py 起不来
   （会明说缺哪个文件，不拿旧表凑合）
3. 首次配对二选一：
   - 在 AP2 设备空间→连接电脑端→云端远程，复制配对信息，粘贴到电脑端
   - 或电脑端生成 `配对二维码.png`，用 AP2 扫码
4. 填 GitHub 中转仓库和令牌，只存本机 `ap2_pc_config.json`
5. 窗口开着即在线，关窗口即停止
6. 开机自启：双击 `设置开机自启.bat`（往启动文件夹放快捷方式）；取消双击 `取消开机自启.bat`

依赖（见 `requirements.txt`）：

- 必需 `cryptography`（队列加密），启动脚本会自动装
- 可选 `Pillow`（截屏）、`qrcode`（配对二维码），不装也能跑，对应功能明说不可用

日志在同目录 `ap2_pc.log`（512KB 轮转留 3 份）。配置损坏不会崩：
会自动备份成 `ap2_pc_config.json.bad-时间` 并引导重新配对；只缺仓库/令牌时补填即可，不用重新配对。

## 内置 Clash（代理上网，精简版：只要能上网）

不用单独装 Clash。核心（mihomo v1.19.35 Windows amd64 兼容版）随电脑端包
内置在 `clash-core/`（压缩包约 22MB，解压后约 61MB），离线解包即用——
没代理时从 GitHub 下载核心可能下不动，所以在线下载只作更新/兜底。
来源/校验码/许可证（GPL-3.0）见 `clash-core/NOTICE.md`。
杀毒可能误报未签名的代理核心：被拦时放行解包出的 `clash/mihomo.exe`，
不要关杀毒、不要下不明来源核心。

首次使用（离线也能走完前两步）：

1. 双击 `电脑Clash设置.bat`：自动离线解包核心
2. 粘贴机场订阅链接（输入不显示，只存本机 `clash/clash_config.json`，
   不发手机、不进日志）；订阅拉取一般直连机场域名，
   拉不动就把订阅配置文件放电脑上运行
   `python ap2_pc.py --clash import 文件路径` 本地导入
3. 自动更新订阅并启动，本地代理 `127.0.0.1:7890`，
   节点自动测速选最快（只用订阅里的节点，不用自带分组/规则，
   免得 GEO 规则首次启动还要联网下数据）
4. 按提示决定是否开系统代理：开之前存好原设置，
   关/停止时原样恢复，不会把电脑弄断网

以后：手机里说「启动电脑Clash」「停止电脑Clash」「电脑Clash状态」
「电脑Clash更新订阅」「电脑Clash测连通」「开电脑系统代理」；
或电脑上 `python ap2_pc.py --clash start|stop|status|update|test|proxy-on|proxy-off`。
更新核心（兜底）：`python ap2_pc.py --clash update-core`，只认官方发布并校验。

## 能力表（kind 协议，手机端按此加按钮）

跨端协议唯一真源是同目录 `protocol.json`：75 种 kind、text 参数形状、
确认要求、协议常量/上限都在那里改。电脑端运行时读它
（ap2_protocol.py），手机端 PcProtocol.kt 由
tools/gen_pc_protocol.py 从它生成，CI 跑 tools/check_pc_protocol.py
校验两端 kind/参数/确认一致。下表是给人看的说明，与 protocol.json
冲突时以 protocol.json 为准（CI 会抓文档漏 kind）。

`execute(kind, text, confirmed)`，三条路线（云端队列/局域网/打洞）共用同一套。
标 **确认** 的 kind，手机端必须先弹确认、带 `confirmed=true` 才执行，电脑端未确认直接拒绝。
手机端应先发 `capabilities`（或看心跳里的 `capabilities`/`version` 字段）再决定显示哪些按钮，
没列出的能力别显示。发 `help` 也能拿到简表。

| kind | text 格式 | 确认 | 说明 / 平台 |
|---|---|---|---|
| ping | 空 | | 在线 + 电脑端版本 |
| batch | JSON 数组 [{kind,text,confirmed}] ≤8 | 逐件 | 一次多件逐件执行，确认类逐件把关，一件失败不拖后面（v1.5 对齐手机直控 batch） |
| status | 空 | | 主机名/系统/用户目录/磁盘剩余/版本 |
| capabilities | 空 | | JSON：version/platform/capabilities/confirm_required |
| help | 空 | | 命令简表 |
| list | 目录（空=用户目录） | | 最多 200 项，文件夹带 `/` |
| file-get | 文件路径 | | ≤200KB，返回 base64 |
| open | 文件/文件夹/网址/程序名 | | 找不到明说 |
| reveal | 文件/文件夹路径 | | 在资源管理器/访达里定位选中；Linux 打开所在文件夹（需 xdg-open） |
| clipboard-get / clipboard-set | 空 / 文本（`clear`=清空） | | 超 4000 字截断并明说总数；Windows/macOS；Linux 需 xclip/xsel/wl-clipboard |
| clipboard-image | 空=取 / 图片路径=设 | | 取：剪贴板图片存 `~/AP2接收/`，没图片明说；设：只限用户目录内图片（Linux/macOS 只收 PNG）；Linux 需 xclip/wl-clipboard |
| processes | 空 / 关键词 | | 按内存从大到小前 60（Windows 解析 tasklist）；给关键词只列匹配的 |
| process-info | 进程名或 PID | | 内存/CPU/线程/启动时间/路径/命令行；没找到明说 |
| screenshot | 空 | | 需 Pillow，存到 `~/AP2接收/` |
| download | http(s) 地址 | | 流式下载限 200MB，存 `~/AP2接收/`，同名自动改名不覆盖，失败删半截文件 |
| file-put | `文件名\|base64` | | ≤2MB，存 `~/AP2接收/`，同名自动改名不覆盖（局域网 upload 同理） |
| volume | 空=查 / `0-100` / `up` `down` `mute` `unmute` | | Windows 精确调（Core Audio）；macOS osascript；Linux 需 pactl/amixer |
| brightness | 空=查 / `0-100` | | 笔记本内屏（Windows WMI、Linux brightnessctl/背光）；台式机外接屏/macOS 明说调不了 |
| media | `play-pause`/`next`/`prev`/`stop` | | Windows 媒体键；Linux 需 playerctl；macOS 不支持明说 |
| notify | `标题\|内容` | | Windows 右下角气泡；macOS 通知中心；Linux 需 notify-send |
| type-text | 文本（≤2000 字） | **确认** | 向当前窗口打字；Windows SendInput（中文可）；Linux 需 xdotool；macOS 需辅助功能权限 |
| key | 如 `ctrl+c` `alt+tab` `win+d` | **确认** | Windows 全支持；Linux 需 xdotool；macOS 仅单字符组合 |
| mouse | `move x y` / `click [left\|right\|middle]` / `move-click x y` / `scroll n` | **确认** | Windows；Linux 需 xdotool；macOS 不支持明说 |
| window-list | 空 | | Windows 列窗口标题；Linux 需 wmctrl/xdotool |
| kill-process | 进程名或 PID | **确认** | 系统关键进程和电脑端自己拒绝结束 |
| sysinfo | 空 | | 汇总：系统/CPU 型号核数/内存/CPU 占用或负载/磁盘/IP/开机时长 |
| disk | 空 | | 各盘总/已用/剩余 |
| battery | 空 | | 笔记本电量+充放电；台式机明说无电池 |
| network | 空 | | 主机名/本机 IP/1 秒实测网速（macOS 只给 IP） |
| wifi | 空 | | 当前 SSID/信号/信道；没连/无无线网卡明说；Linux 需 nmcli/iwgetid |
| net-ping | 主机或 IP（可加 `\|次数` 1-10） | | 测通不通+延迟；Windows「无法访问」不假装通；无 ping 权限明说。不做下载测速（耗流量、受服务器影响），实时网速看 network |
| uptime | 空 | | 已开机时长 |
| shutdown / restart | 空 | **确认** | Windows 延迟 15 秒、Linux 延迟 1 分钟，可取消 |
| shutdown-cancel | 空 | | 取消倒计时中的关机/重启 |
| lock / sleep | 空 | **确认** | Windows/macOS；Linux 需 loginctl/systemctl |
| file-search | `关键词` 或 `目录\|关键词` | | 只搜用户目录内，深度≤6，最多 50 个，15 秒超时明说 |
| file-hash | `路径`（可加 `\|md5`/`sha1`/`sha512`） | | 默认 SHA256，流式算限 1GB；验下载文件对不对 |
| dir-size | 目录（空=用户目录） | | 总大小/文件数 + 最占地方子项 + 最大 5 个文件；超 20 万文件/20 秒明说只算一部分 |
| recent-files | `[目录][\|天数]`（默认用户目录/7 天） | | 只查用户目录内、深度≤6，最新 50 个带时间大小 |
| zip | 文件/文件夹路径 | | 只限用户目录内，源≤50MB、≤1000 文件，产物进 `~/AP2接收/` |
| unzip | zip 路径 | | 只限用户目录内，解压后≤200MB，防路径越界（zip-slip） |
| mkdir | 目录路径 | | 只限用户目录内 |
| rename | `旧路径\|新路径` | | 只限用户目录内，目标已存在不覆盖 |
| copy-file | `源路径\|目标路径` | | 只限用户目录内单个文件 ≤200MB，目标是文件夹则放进去，不覆盖 |
| trash-file | 文件/文件夹路径 | **确认** | 移到回收站可恢复，只限用户目录内；Linux 需 gio/trash-cli |
| services | 空 / 关键词 | | 空=只列运行中前 60；Windows Get-Service、Linux systemctl、macOS launchctl |
| service-control | `start\|服务名`（或 stop/restart） | **确认** | 系统关键服务拒绝停/重启；要管理员权限时明说；macOS 不支持明说 |
| delete-file | 文件路径 | **确认** | 只删用户目录内单个文件；文件夹/系统目录/电脑端自身目录拒绝 |
| wake | `MAC地址`（可加 `\|广播地址`） | | 同网唤醒别的设备（WoL 魔术包）；对方需开网络唤醒 |
| shell | 命令 | 危险词需确认 | 60 秒超时，输出截 8000 字，Windows 中文输出自动按 GBK 解码防乱码 |
| ui-tree / ui-read | [窗口/元素名] | | Windows 无障碍树列元素/读文本，非 Windows 明说不支持 |
| ui-click / ui-set-text | 元素名或编号 / 元素名\|文本 | **确认** | 按无障碍树点击/填字，不靠坐标 |
| browser-open / browser-search / browser-fetch | 网址 / 关键词 / 网址 | | 打开/搜索/抓网页正文 |
| voice-command / voice-wake-status | 小欧小欧+指令 / 空 | | 语音指令解析（危险动作仍走确认）/ 查唤醒监听状态 |
| screenshot-translate | 空 | | 截屏+OCR（没装 OCR 明说，翻译交手机模型） |
| memory-put / memory-get / memory-list | qualifier\|内容或memory\|内容 / 空 / 空 | | 与手机记忆/限定词同步 |
| plugin-list / plugin-run | 空 / 插件名[\|参数] | plugin-run **确认** | 电脑端插件 |
| model-config-export / model-config-import | 空 / JSON | | 模型配置同步，密钥打码不明文 |
| voice-call-start / voice-call-stop / voice-call-status | 空 | | 电脑端语音通话常听开关/状态 |
| voice-speak | 要朗读的文本 | | Windows 自带语音合成优先 |
| clash | status/start/stop/update/test/proxy-on/proxy-off/update-core/help | | 电脑内置 Clash 代理：状态/启停/更新订阅/测连通/系统代理开关（存原值可恢复）；订阅链接只在电脑上填，远程发链接会被拒绝 |

Windows 全量 75 种（基础 50 + net-ping + screenshot + Windows 专属 22）；
Linux/macOS 按本机工具实际探测声明，capabilities 里没有的手机端别显示。

## 安全

- 队列 AES-GCM 加密，云端只有密文；配对密钥和 GitHub 令牌只存电脑本机
  （`ap2_pc_config.json` 已进 `.gitignore`，别手动提交）
- 危险操作（打字/快捷键/鼠标/杀进程/关机/重启/删文件/移回收站/启停服务/锁屏/睡眠
  + shell 危险词，含 net stop/systemctl stop/sc delete 等）
  必须在 AP2 确认，电脑端二次把关
- 写文件类操作只限用户目录内，防误删系统文件
- 局域网连接码建议设置（配置 `pair_code`，AP2 填同一个）；没设时启动会提醒，
  同网设备都能连
- 同步失败自动退避重试（5→10→20→40→60 秒封顶）；单个任务出错不拖死主循环；
  上传失败重试不会重复执行已完成的任务

## 验收清单（真机逐项打勾）

- [ ] 双击启动脚本：无 Python/缺库时给中文提示；正常启动显示 v1.6
- [ ] 配对后 AP2 发 ping/status，看到版本号；capabilities 返回能力清单
- [ ] 音量：查、设 30、up/down、mute/unmute 都对
- [ ] 媒体：播放中 play-pause/next/prev 有效
- [ ] notify：电脑右下角弹气泡
- [ ] type-text/key/mouse：未确认被拒；确认后记事本里真打进去、ctrl+s 真生效
- [ ] window-list/disk/battery/network/uptime 数据和电脑实际一致
- [ ] file-search/zip/unzip/mkdir/rename 在用户目录内真生效；删系统路径被拒
- [ ] delete-file/kill-process/shutdown 未确认被拒；shutdown 确认后 15 秒内
      shutdown-cancel 能取消
- [ ] wake：同网另一台开了 WoL 的设备能被唤醒（没开则明说条件，不算失败）
- [ ] 断网/拔网线：窗口显示退避重试，恢复后自动同步，不用重启
- [ ] 设置开机自启后重启电脑，电脑端自动打开；取消后不再自启
- [ ] shell 跑中文输出命令（如 `dir`、`echo 中文`）不乱码
- [ ] sysinfo 的 CPU/内存/磁盘和任务管理器一致；wifi 显示当前 SSID 和信号
- [ ] brightness：笔记本查/设 50 真变；台式机明说调不了（不算失败）
- [ ] 电脑复制一张图片后 clipboard-image 能存到 AP2接收；复制文字时明说没有图片；
      clipboard-image=图片路径 后能在电脑粘贴出来
- [ ] processes 关键词过滤对；process-info 查某个 PID 的路径/命令行对
- [ ] services 列运行中服务；service-control 未确认被拒，确认后重启一个普通服务
      （如 Spooler 打印服务）真生效，停 rpcss 被拒
- [ ] net-ping 路由器 IP 通并有延迟；ping 一个不存在的 IP 明说不通
- [ ] file-hash 和电脑上 certutil -hashfile 结果一致；dir-size 找大文件夹合理；
      recent-files 能看到刚改的文件
- [ ] copy-file 不覆盖已有文件；trash-file 未确认被拒，确认后文件进回收站能还原；
      reveal 在资源管理器里选中文件
- [ ] download/file-put 同名文件第二次自动改名，旧文件还在

自测（不联网）：`python3 -m unittest test_execute test_lan_auth test_clash_pc test_protocol`，
95 项（execute 54 + 局域网签名 19 + Clash 17 + 协议契约 5），75 种 kind 全部有测试提及，危险分支
只测未确认被拒或 mock，文件操作在临时目录里跑；Windows 分支用 mock
验解析逻辑，真机仍按上面清单验收。
