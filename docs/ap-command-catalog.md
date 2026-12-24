# AP 直控工具目录（Muse 用）

从源码注册自动提取并逐个核对，共 197 个工具（核心 5 + 全部插件工具；实际能调的以手机上插件开关为准，用户关掉的插件直控也调不了）。核对日期 2026-12-22，本地攒，未构建。

## 用法

`python3 tools/ap_command.py send <工具名> '<参数JSON>' --wait 40`；批量 `batch '[{"tool":"datetime","args":{"text":"现在几点"}}]'`，件数不限（防失控顶 200 件）。批量每件的参数键用 `args`，也兼容别名 `params`（发送端与 AP 端都会统一成 args）；单发直接给参数 JSON 本身，不要再套 args/params。

通用参数：绝大多数工具只认 `{"text":"完整中文指令"}`，text 要带清对象和参数（具体格式看每行说明），不要只填英文动作词。空 `{}` 会被拒，例外只有 `screen`（默认读屏）、`capability_list`（列工具）、`browser_read`（读当前网页）三个；浏览器其余工具是结构化参数（url/field/value/direction/steps 等），按表里示例给，只给 text 多半失败或走默认。

## 三个易错（2026-12-21 真机实测）

- `open_app` 是真名，参数 `{"app":"微信"}`；但「设置/系统设置/相机/相册/日历/下载目录/文件管理器」被排除让给专用工具，打开设置用 `open_settings`，且应用须先在设置→应用接入授权，未接入不操作。实测 `open_app {"text":"打开设置"}` 未执行就是这个原因。
- `app_operate` 只认句式「在<应用>里<上滑/下滑/左滑/右滑/点中间/返回/刷下一个/刷上一个>」，如 `{"text":"在抖音里上滑"}`；「打开设置」不合句式报没听清。需应用接入 operate 授权 + 根/Shizuku/无障碍任一通道。
- `battery` 不是手机工具（那是电脑端 pc_status 的子项）；手机电量用 `system_status {"text":"电量多少"}`。

## 全部工具

| 工具名 | 中文名 | 参数示例 | 说明 | 来源 |
|---|---|---|---|---|
| action_timing | 动作耗时 | `{"text":"<完整中文指令>"}` | 看最近工具动作的排队/执行/总耗时，慢在哪一段一目了然。例：动作耗时 | FreefallPackTools.kt |
| add_calendar | 新建日程 | `{"text":"<完整中文指令>"}` | 打开系统日历新建日程，填好标题时间，确认再保存 | BuiltinPlugins.kt |
| agent_mode | 操作模式 | `{"text":"<完整中文指令>"}` | 切换操作模式：演练模式只报计划不真点、指导模式只讲解指位置、直接模式照常真执行；说「演练演示」不用模型先看一遍当前屏报计划。例：开启演练模式 / 指导模式 / 直接模式 / 现在什么模式 / 演练演示 | FreefallPackTools.kt |
| app_manager | 应用管理 | `{"text":"<完整中文指令>"}` | 应用管理：列出已装应用/安装APK/卸载应用/停止应用。例：列出已装应用；安装 Download/xxx.apk；卸载 微信；停止应用 微信 | Ap1DeviceTools.kt |
| app_operate | 操作接入应用 | `{"text":"在抖音里上滑"}`（只认 在X里+上滑/下滑/左滑/右滑/点中间/返回/刷下一个/刷上一个；需应用接入 operate 授权） | 在用户已接入并授权操作的应用里上滑/下滑/左滑/右滑/点中间/返回，如抖音刷下一个 | Tools.kt |
| app_snapshot_watch | 应用快照与关注 | `{"text":"<完整中文指令>"}` | 应用分析：拍已装应用快照（包名/版本/权限/来源/大小）并与现在对比新增/消失/升级/权限变化；关注应用订阅清单增删与 JSON 导入导出（备份信封查重合并）。例：「应用快照 保存」「应用快照 对比」「关注应用 添加 微信」「关注应用 导出」「关注应用 导入 Download/关注清单.json」 | AppSnapshotWatch.kt |
| app_usage | 应用使用时长 | `{"text":"<完整中文指令>"}` | 今天各应用用了多久（需开使用情况访问） | BuiltinPlugins.kt |
| archive_inspect | 拆包查看 | `{"text":"<完整中文指令>"}` | 拆 jar/apk/zip 看结构：文件数、class 数、dex、原生库、入口类、反射加载、签名。例：拆包查看 Download/xxx.jar；反编译看看 xxx.apk（只看结构不反编译源码） | DshPackTools.kt |
| ask_model | 问另一个模型 | `{"text":"<完整中文指令>"}` | 把问题发给已配置的另一份模型配置（第二意见）。例：问另一个模型 这个方案靠谱吗；列出可问的模型 | Ap1PackTools.kt |
| batch_files | 批量处理文件 | `{"text":"<完整中文指令>"}` | 批量改名/移动/复制手机存储里的文件，一次最多 200 个。如「批量把下载目录里所有 jpg 改名为 照片-序号」「批量把文件名里的「旧」替换成「新」」「把下载目录里所有 apk 批量移动到文档目录」「批量复制下载目录里的 pdf 到文档目录」；没说范围默认下载目录，只处理这一层（含子文件夹要明说） | FileOfficeTools.kt |
| bluetooth_devices | 蓝牙设备 | `{"text":"<完整中文指令>"}` | 蓝牙开没开、已配对设备 | BuiltinPlugins.kt |
| bluetooth_manage | 蓝牙管理 | `{"text":"<完整中文指令>"}` | 蓝牙：扫描附近设备（15秒自动停）/连接蓝牙耳机等设备/看已配对列表/连接状态。例：扫蓝牙；连接蓝牙耳机；蓝牙配对了哪些；耳机连上了吗 | Ap1DeviceTools.kt |
| bookmarks | 网址收藏 | `{"text":"<完整中文指令>"}` | 收藏网址/看收藏/打开收藏 | BuiltinPlugins.kt |
| browser_click | 点击网页 | `{"text":"登录"}` 或 `{"selector":"#login"}`（text 只填按钮/链接文字，不要整句指令） | 在通用浏览器当前页面按文字或 CSS 选择器点击按钮/链接，点完返回新页面清单。重名按钮会明说并给出选择器，改用 selector 再点 | BrowserAutomationTools.kt |
| browser_console | 网页控制台 | `{"text":"看网页报错"}` | 看网页控制台报错和最近网络请求。例：看网页报错 | Ap1DeviceTools.kt |
| browser_eval | 网页执行JS | `{"text":"执行JS document.title"}` 或 `{"value":"document.title"}` | 在通用浏览器当前页执行 JS 并返回结果，如 document.title | Ap1DeviceTools.kt |
| browser_fill | 填网页表单 | `{"field":"账号","value":"要填的内容"}`（或 selector 代替 field；密码加 `"sensitive":true`，填完提交加 `"submit":true`；只给 text 会失败） | 在通用浏览器当前页面填输入框：field 是输入框提示词/标签（如 账号、密码），或用 selector 指定。填密码必须 sensitive=true（不落盘不回显）；submit=true 填完直接提交表单。填完返回页面清单确认 | BrowserAutomationTools.kt |
| browser_hover | 网页悬停 | `{"text":"网页悬停「更多」"}` 或 `{"selector":"#menu"}` | 悬停网页元素触发下拉菜单。例：网页悬停「更多」 | Ap1DeviceTools.kt |
| browser_open | 打开网页并读 | `{"url":"https://example.com"}`（只认 url，给 text 会报没说清网址） | 在通用浏览器打开网址并返回页面文字、链接、输入框、按钮清单。操作顺序：先 browser_open 打开并看返回的输入框/按钮清单，再 browser_fill 填、browser_click 点，最后 browser_read 确认结果。通用浏览器会到前台，用户看得见可接管；登录态保留，登过一次不用重登。验证码/扫码/短信码模型过不了，要让用户在前台手动完成后再继续。 | BrowserAutomationTools.kt |
| browser_press | 网页按键 | `{"text":"网页按回车"}` 或 `{"value":"Enter"}`（回车/退出/Tab/方向键） | 在网页里按键：回车/退出/Tab/方向键。例：网页按回车 | Ap1DeviceTools.kt |
| browser_read | 读当前网页 | `{}` 或 `{"text":"读当前网页"}`（不看参数） | 读通用浏览器当前页面：文字、链接、输入框、按钮清单，不重新打开。点完/填完/用户手动登录后用它确认现在到哪一步了 | BrowserAutomationTools.kt |
| browser_scroll | 滚动网页 | `{"direction":"down"}`（down/up/top/bottom，`amount` 像素可选；只给 text 会默认向下滚） | 在通用浏览器当前页面滚动：direction 为 down/up/top/bottom，amount 为像素（不给滚一屏）。滚完返回页面清单（懒加载内容会出现） | BrowserAutomationTools.kt |
| browser_select | 网页选下拉 | `{"text":"网页选「北京」"}`，或 `{"text":"城市","value":"北京"}` / `{"selector":"#city","value":"北京"}`（text 是下拉框提示词） | 选网页下拉框选项。例：网页选「北京」 | Ap1DeviceTools.kt |
| browser_steps | 网页多步操作 | `{"steps":[{"action":"open","url":"https://example.com"},{"action":"click","text":"登录"}]}`（步数不限防失控顶 500 步，只给 text 会失败） | 在通用浏览器连做多步（步数不限，防失控顶 500 步）：steps 每步 {action:open/read/click/fill/scroll/back/reload, url, text, selector, field, value, sensitive, submit, direction, amount}。如登录：open 登录页→fill 账号→fill 密码(sensitive=true)→click 登录。逐件回执，任一步失败停下明说停在哪步。操作顺序：先 browser_open 打开并看返回的输入框/按钮清单，再 browser_fill 填、browser_click 点，最后 browser_read 确认结果。通用浏览器会到前台，用户看得见可接管；登录态保留，登过一次不用重登。验证码/扫码/短信码模型过不了，要让用户在前台手动完成后再继续。 | BrowserAutomationTools.kt |
| browser_wait | 等网页元素 | `{"text":"等网页「加载完成」出现"}` | 等网页文字出现（最多20秒）。例：等网页「加载完成」出现 | Ap1DeviceTools.kt |
| calculator | 计算 | `{"text":"<完整中文指令>"}` | 四则运算和常用单位换算 | BuiltinPlugins.kt |
| capability_list | 能力清单 | `{}` 或 `{"text":"有什么工具"}` | 简洁分类列已启用工具；说「列出全部工具」才全列。任务句不许调它 | Tools.kt |
| capture_privacy | 截图排除 | `{"text":"<完整中文指令>"}` | 把应用加入截图排除名单：它在前台时读屏/截屏/编号看屏/通话看屏都不截。例：截图排除 微信 / 取消截图排除 微信 / 查看截图排除 | FreefallPackTools.kt |
| change_review | 变更审阅 | `{"text":"<完整中文指令>"}` | 改文件前快照、改后看差异、一键撤销恢复。例：快照 Download/报告.docx；查看变更 快照号；撤销变更 快照号；列出快照 | Ap1PackTools.kt |
| chat_branch | 会话分支 | `{"text":"<完整中文指令>"}` | 例「会话分支 克隆」把当前对话克隆成新分支页（原对话不动）；「对话长图」把当前对话导出成长图存 Download。 | Ap1CoreTools.kt |
| chat_manage | 对话管理 | `{"text":"<完整中文指令>"}` | 模型侧对话管理：列出对话/找对话/读对话/重命名对话/删除对话。例：找对话 APK；列出对话；把对话「旧名」改名为「新名」 | Ap1PackTools.kt |
| check_app | 查应用 | `{"text":"<完整中文指令>"}` | 查某个应用装没装 | BuiltinPlugins.kt |
| checkpoint_undo | 撤销整轮 | `{"text":"<完整中文指令>"}` | 检查点：查看最近轮次的写工具 journal，或把最近一轮的文件改动整轮撤销（恢复执行前镜像、删本轮新建文件；发送/命令/设置等不可逆副作用会明说没撤销什么）。例：「撤销整轮」「查看检查点」「撤销整轮 轮次号」 | CheckpointJournal.kt |
| clipboard_read | 读剪贴板 | `{"text":"<完整中文指令>"}` | 读剪贴板内容 | BuiltinPlugins.kt |
| clipboard_write | 写剪贴板 | `{"text":"<完整中文指令>"}` | 把文字复制到剪贴板 | BuiltinPlugins.kt |
| coding_suite | 编程套装 | `{"text":"<完整中文指令>"}` | 编程模式开关 + 工作区 AGENTS.md 注入。例：开启编程模式；关闭编程模式；查看编程说明 | Ap1PackTools.kt |
| color_convert | 颜色换算 | `{"text":"<完整中文指令>"}` | HEX/RGB/HSL 颜色值互转 | BuiltinPlugins.kt |
| context_limiter | 上下文限层 | `{"text":"<完整中文指令>"}` | 限制每轮带的历史轮数省额度，或开关环境注入（时间/电量/前台应用）。例：上下文只带最近10轮；取消上下文限制；关闭环境注入 | Ap1PackTools.kt |
| copy_file | 复制文件 | `{"text":"<完整中文指令>"}` | 复制手机存储里的文件到另一个目录，如把 a.txt 复制到下载目录 | BuiltinPlugins.kt |
| countdown | 倒数日 | `{"text":"<完整中文指令>"}` | 记一个重要日子/看还有几天 | BuiltinPlugins.kt |
| crossref_search | 学术检索 | `{"text":"<完整中文指令>"}` | Crossref 学术检索（免key）：按关键词/DOI查论文。例：学术检索 transformer；查DOI 10.1038/nature12373 | Ap1PackTools.kt |
| currency_convert | 汇率换算 | `{"text":"<完整中文指令>"}` | 实时汇率换算（公开免密钥接口） | BuiltinPlugins.kt |
| custom_prompt | 自定义提示词 | `{"text":"<完整中文指令>"}` | 全局系统提示词：例「系统提示词 set 你是简洁的助手」设置（每轮带给模型）、「系统提示词 查看」、「系统提示词 清空」恢复默认。 | Ap1CoreTools.kt |
| date_interval | 日期间隔 | `{"text":"<完整中文指令>"}` | 两个日期相隔几天/N天后或前是几号 | BuiltinPlugins.kt |
| datetime | 时间日期 | `{"text":"现在几点"}` | 查当前时间和日期 | BuiltinPlugins.kt |
| delete_files | 删文件 | `{"text":"<完整中文指令>"}` | 删除手机存储里的文件：按类型批量删（如删除下载目录里全部apk安装包）、按路径删（如删除 /Download/a.apk）、按名字删（如删除文件 报告.pdf）、删带序号的重复下载副本（如删除下载目录里 AP2.apk 带序号的副本）。用户刚列完文件说「全部删除」时，把范围写进 text，如「删除下载目录里全部apk」。删文件用这个，不要把中文句子丢给终端，也不要在正文里仿冒直达标注假报已删 | BuiltinPlugins.kt |
| device_info | 设备信息 | `{"text":"<完整中文指令>"}` | 型号、系统版本、屏幕和网络地址 | BuiltinPlugins.kt |
| device_location | 我的位置 | `{"text":"<完整中文指令>"}` | 查手机当前位置（经纬度/精度）。例：我在哪；查位置 | Ap1DeviceTools.kt |
| diagnostics_export | 诊断导出 | `{"text":"<完整中文指令>"}` | 导出诊断包 zip 到 Download：版本、设备、运行日志（已脱敏）、崩溃记录、节点状态。例：导出诊断 / 诊断包 | DshPackTools.kt |
| dial | 拨号 | `{"text":"<完整中文指令>"}` | 打开拨号盘并填好号码，不直接拨出 | BuiltinPlugins.kt |
| dnd_bluetooth | 勿扰蓝牙开关 | `{"text":"<完整中文指令>"}` | 开关勿扰模式/蓝牙（蓝牙关闭走系统设置） | BuiltinPlugins.kt |
| dns_lookup | 域名解析 | `{"text":"<完整中文指令>"}` | 解析域名对应的 IP 地址 | BuiltinPlugins.kt |
| douyin_download | 保存抖音视频 | `{"text":"<完整中文指令>"}` | 把抖音分享链接的视频保存到 Download（只处理你发的链接）。例：保存抖音 https://v.douyin.com/xxxx | Ap1ExtraTools.kt |
| encode_decode | 编码解码 | `{"text":"<完整中文指令>"}` | Base64/URL 编解码、JSON 格式化校验 | BuiltinPlugins.kt |
| encrypted_share | 加密分享 | `{"text":"<完整中文指令>"}` | 把文字做成加密分享包文件（带口令、7天/30天/永久有效期），或打开别人给的分享包。例：加密分享 口令：abc 有效期30天 内容：要分享的话；打开加密分享 Download/xxx.ap2share 口令：abc | DshPackTools.kt |
| engine_control | 引擎管理 | `{"text":"<完整中文指令>"}` | 节点引擎管理：状态/启动/停止/重启/日志/重置。例：引擎状态；重启引擎；引擎日志 | DshPackTools.kt |
| file_hash | 文件校验 | `{"text":"<完整中文指令>"}` | 算下载目录里文件的 MD5/SHA-256，可比对校验值 | BuiltinPlugins.kt |
| file_info | 文件信息 | `{"text":"<完整中文指令>"}` | 查手机存储里一个文件的大小、修改时间，如文件信息 报告.pdf | BuiltinPlugins.kt |
| file_unzip | 解压文件 | `{"text":"<完整中文指令>"}` | 把下载目录里的 zip 解压到同名文件夹 | BuiltinPlugins.kt |
| file_zip | 压缩文件 | `{"text":"<完整中文指令>"}` | 把下载目录里的文件打包成 zip | BuiltinPlugins.kt |
| find_file | 找文件 | `{"text":"<完整中文指令>"}` | 在手机存储里按名字或类型找文件，如找 apk 安装包、找文件 名字、最近下载 | BuiltinPlugins.kt |
| flashlight | 手电筒 | `{"text":"打开手电筒"}` / `{"text":"关闭手电筒"}` | 开关手电筒 | BuiltinPlugins.kt |
| generate_image | 生成图片 | `{"text":"<完整中文指令>"}` | 真生成图片并显示在对话里、存相册。用户要画图/生图/来一张图/壁纸/插画时必须调用本工具，不要只回描述词、不要说没有生图工具（直接执行不确认，可能扣额度） | BuiltinPlugins.kt |
| generate_image_ref | 参考图生图 | `{"text":"<完整中文指令>"}` | 按参考图生成/修改图片（Gemini原生，直接执行不确认，可能扣额度）。例：参考图 Download/cat.jpg 把背景换成海边 | Ap1ExtraTools.kt |
| generate_video | 生成视频 | `{"text":"<完整中文指令>"}` | 真生成视频并存相册。用户要生成/拍一段视频时必须调用本工具，不要说视频工具没挂进来/没有视频工具（直接执行不确认，可能扣额度；可停可续） | BuiltinPlugins.kt |
| github_query | GitHub查询 | `{"text":"<完整中文指令>"}` | 查询 GitHub 用户/仓库/问题/发布/文件：发 github.com 链接（带路径锚点也行）、api.github.com 或 raw 链接、owner/repo、用户名都行；填了令牌就带令牌查 | BuiltinPlugins.kt |
| goal_plan | 目标与计划模式 | `{"text":"<完整中文指令>"}` | 目标模式（设目标/完成样子/轮数默认20上限100/可选检查命令与预算，单独检查确认完成，模型自报不算；自动多轮连跑入口未开）与计划模式（只商量不执行，写工具硬拦）。例：设定目标 把唤醒修好；完成样子：能唤醒；最多20轮；查看目标；本轮改动：修了误触发；检查目标；暂停目标；恢复目标；开启计划模式；实施计划 | Ap1PackTools.kt |
| habit_check | 习惯打卡 | `{"text":"<完整中文指令>"}` | 给习惯打卡/看连续天数 | BuiltinPlugins.kt |
| holiday_countdown | 节假日倒数 | `{"text":"<完整中文指令>"}` | 下一个法定假期还有几天（内置2026年官方安排） | BuiltinPlugins.kt |
| http_tools | 通用HTTP请求 | `{"text":"<完整中文指令>"}` | 通用 HTTP 请求：GET/POST/PUT/DELETE、带请求头和正文、ping测试。例：http请求 POST https://example.com/api {"a":1}；ping example.com | Ap1PackTools.kt |
| image_compress | 压缩图片 | `{"text":"<完整中文指令>"}` | 把最近一张照片压缩成 JPG 存到相册 Aperio 文件夹 | BuiltinPlugins.kt |
| image_convert | 图片转格式 | `{"text":"<完整中文指令>"}` | 把最近一张图片转成 PNG/WebP 存到相册 Aperio 文件夹 | BuiltinPlugins.kt |
| image_crop | 裁剪图片 | `{"text":"<完整中文指令>"}` | 本地裁剪/去界面/去贴纸用户自己的图片（本机处理不经模型，直接执行）。去除多余的部分还有贴纸/去抖音界面只留画面/裁掉上边20%/四边裁5%/裁成正方形；附图优先没附图最近一张，原图保留新图另存相册 Aperio | ImageEditTools.kt |
| image_filter | 图片滤镜 | `{"text":"<完整中文指令>"}` | 本地滤镜/美颜：暖色/冷色/黑白/调亮/调暗/鲜艳/磨皮美颜（轻度柔化），强度轻中重明说哪种；附图优先，原图保留 | ImageEditTools.kt |
| image_info | 图片信息 | `{"text":"<完整中文指令>"}` | 最近一张图片（或带关键词）的尺寸/大小/拍摄信息 | BuiltinPlugins.kt |
| image_rotate | 旋转图片 | `{"text":"<完整中文指令>"}` | 本地旋转/翻转：转正/向右转90度/向左转/左右翻转/上下颠倒，角度不清默认右转90并明说；附图优先，原图保留 | ImageEditTools.kt |
| image_text | 图片加文字 | `{"text":"<完整中文指令>"}` | 本地加文字/加水印：右下角加文字 xlm/加个水印写 xlm，位置解析没说默认右下角，半透明可选；附图优先，原图保留 | ImageEditTools.kt |
| ledger | 记账 | `{"text":"<完整中文指令>"}` | 记一笔账/看本月账本合计 | BuiltinPlugins.kt |
| life_calc | 生活计算 | `{"text":"<完整中文指令>"}` | BMI/油耗/房贷月供 | BuiltinPlugins.kt |
| linux_env | 本机Linux | `{"text":"<完整中文指令>"}` | 本机 Linux 环境（proot Ubuntu）：查状态，或在 Ubuntu 里跑命令。需要手机已装 Termux + proot-distro 并装好 ubuntu，没装会明说怎么装。例：Linux环境状态；Ubuntu里执行 uname -a | DshPackTools.kt |
| list_files | 列目录 | `{"text":"<完整中文指令>"}` | 列出手机存储某个目录里的文件，如列目录 下载目录、列出目录 /Download | BuiltinPlugins.kt |
| local_summary | 本地摘要 | `{"text":"<完整中文指令>"}` | 本地抽句摘要，不联网不走模型 | BuiltinPlugins.kt |
| long_task_plan | 长任务计划 | `{"text":"<完整中文指令>"}` | 目标/计划长任务：建计划拆步骤，一步步推进到完成或取消，进度随时查。text 填完整说法，如「建计划 搬家：打包；找车；退租」「查看计划」「计划「搬家」进度」「完成计划「搬家」第1步」「给计划「搬家」加一步：买箱子」「完成计划「搬家」」「取消计划「搬家」」。步骤用分号隔开。 | WorkflowTools.kt |
| lunar_date | 农历日期 | `{"text":"<完整中文指令>"}` | 查今天或某天的农历 | BuiltinPlugins.kt |
| make_directory | 新建文件夹 | `{"text":"<完整中文指令>"}` | 在手机存储里新建文件夹，如新建文件夹 资料、新建文件夹 /Download/资料；没写目录默认建在下载目录 | BuiltinPlugins.kt |
| make_doc | 生成文档 | `{"text":"<完整中文指令>"}` | 把内容存成文档到下载目录 | BuiltinPlugins.kt |
| make_qr | 生成二维码 | `{"text":"<完整中文指令>"}` | 把文字/链接生成二维码图片存到相册 Aperio 文件夹 | BuiltinPlugins.kt |
| mcp_client | MCP客户端 | `{"text":"<完整中文指令>"}` | 连接 MCP（模型上下文协议）服务器：添加/列出/看工具/调用工具/删除。例：添加MCP 名字 https://example.com/mcp；MCP工具 名字；调用MCP 名字 工具名 {"参数":"值"} | Ap1PackTools.kt |
| mcp_stdio | MCP本地服务 | `{"text":"<完整中文指令>"}` | MCP stdio 本地服务：把用户明确配置的命令拉起成本地 MCP server（逐行 JSON-RPC），看它的工具、调用它的工具。添加只能转述用户原话给的命令，绝不自己编命令；调用只能用已添加的服务名。例：添加本地MCP 文件服务 命令：sh /sdcard/Download/mcp-server.sh；添加本地MCP 名字 通道：根 命令：…（通道可自动/根/Shizuku/本机，默认自动）；本地MCP工具 名字；调用本地MCP 名字 工具名 {"参数":"值"}；列出本地MCP；停止本地MCP 名字；删除本地MCP 名字；测试本地MCP 名字。网络 MCP 服务器用 mcp_client，不要混 | McpStdioTool.kt |
| media_control | 音乐控制 | `{"text":"<完整中文指令>"}` | 暂停/继续/下一首/上一首当前音乐 | BuiltinPlugins.kt |
| memory_tools | 记忆管理 | `{"text":"<完整中文指令>"}` | 模型可调用的记忆增删改查：记住/忘掉/查记忆/列出记忆/改记忆。例：记住我喜欢喝茶；忘掉喝茶；查记忆 茶；列出全部记忆 | Ap1PackTools.kt |
| move_file | 移动文件 | `{"text":"<完整中文指令>"}` | 移动或重命名手机存储里的文件，如把 a.txt 移动到下载目录、移动文件 /Download/a.txt 到 /Documents/ | BuiltinPlugins.kt |
| navigate | 导航 | `{"text":"<完整中文指令>"}` | 打开地图找目的地或附近地点 | BuiltinPlugins.kt |
| nearby_poi | 附近地点 | `{"text":"<完整中文指令>"}` | 查附近地点（药店/餐厅/医院/银行/超市/停车场等，OpenStreetMap）。例：附近的药店；天安门附近的餐厅 | Ap1ExtraTools.kt |
| net_speed | 网速测试 | `{"text":"<完整中文指令>"}` | 测当前下载速度 | BuiltinPlugins.kt |
| notification_digest | 通知摘要 | `{"text":"<完整中文指令>"}` | 按应用汇总最近通知条数和最新一条 | BuiltinPlugins.kt |
| office_edit | 改文档文字 | `{"text":"<完整中文指令>"}` | 直接改 docx/xlsx/pptx 里的文字：替换如「把 报告.docx 里的「张三」替换成「李四」」，追加如「给 报告.docx 追加一段：内容」「给 表格.xlsx 追加一行：内容」「给 演示.pptx 追加：内容」。改前自动备份，可撤销；旧格式 doc/xls/ppt 不能直接改 | FileOfficeTools.kt |
| office_read | 读文档 | `{"text":"<完整中文指令>"}` | 读取手机存储里的文档文字（docx/xlsx/pptx/pdf文本层/txt等）。例：读文档 Download/报告.docx | Ap1PackTools.kt |
| office_undo | 撤销文档修改 | `{"text":"<完整中文指令>"}` | 撤销 Aperio 对文档/PDF 的上次修改并恢复备份，或查看修改记录。如「撤销上次修改 报告.docx」「查看修改记录 报告.docx」 | FileOfficeTools.kt |
| open_app | 开应用 | `{"app":"微信"}`（也认 text/app_name/name/input；设置/系统设置/相机/相册/日历/下载目录/文件管理器被排除，设置用 open_settings） | 打开用户已在应用接入里授权的应用，未接入不操作 | Tools.kt |
| open_calendar | 打开日历 | `{"text":"<完整中文指令>"}` | 打开系统日历 | BuiltinPlugins.kt |
| open_camera | 打开相机 | `{"text":"<完整中文指令>"}` | 打开相机拍照 | BuiltinPlugins.kt |
| open_downloads | 打开下载目录 | `{"text":"<完整中文指令>"}` | 打开系统文件管理器的下载目录 | BuiltinPlugins.kt |
| open_file | 打开文件 | `{"text":"<完整中文指令>"}` | 用手机里合适的应用打开一个文件，如「打开文件 报告.pdf」「打开下载目录里的 报告.docx」 | FileOfficeTools.kt |
| open_gallery | 打开相册 | `{"text":"<完整中文指令>"}` | 打开相册看照片 | BuiltinPlugins.kt |
| open_settings | 打开设置页 | `{"text":"打开WiFi设置"}`（WiFi/蓝牙/显示/声音/电池/系统设置页） | 打开 WiFi/蓝牙/显示/声音/电池等系统设置页 | BuiltinPlugins.kt |
| pc_browser | 电脑浏览器 | `{"text":"<完整中文指令>"}` | 让已配对电脑的浏览器打开网址、搜索、抓网页正文，如「电脑浏览器打开 https://example.com」「电脑浏览器搜索 天气」「电脑抓网页 https://example.com」 | PcControlTools.kt |
| pc_clash | 电脑Clash | `{"text":"<完整中文指令>"}` | 操控已配对电脑内置 Clash 代理（核心随电脑端包内置离线可用）：状态/启动/停止/更新订阅/测连通/开关系系统代理，如「电脑Clash状态」「启动电脑Clash」「电脑Clash更新订阅」「开电脑系统代理」；订阅链接只在电脑上填，不远程发 | PcControlTools.kt |
| pc_clipboard | 电脑剪贴板 | `{"text":"<完整中文指令>"}` | 读/写/清空已配对电脑的剪贴板，如「电脑剪贴板有什么」「把你好复制到电脑剪贴板」 | PcControlTools.kt |
| pc_control | 电脑快捷控制 | `{"text":"<完整中文指令>"}` | 控制已配对电脑的音量、亮度、媒体播放、弹通知、截屏、锁屏、睡眠、关机/重启/取消关机，如「电脑音量调到50」「电脑下一首」「给电脑发通知 开会了」「锁屏电脑」 | PcControlTools.kt |
| pc_delete_file | 删除电脑文件 | `{"text":"<完整中文指令>"}` | 删除已配对电脑用户目录内的单个文件，或移到回收站，如「删除电脑文件 ~/Downloads/a.txt」「把电脑文件 ~/Downloads/a.txt 移到回收站」；系统路径拒绝 | PcControlTools.kt |
| pc_download | 电脑下载 | `{"text":"<完整中文指令>"}` | 让已配对电脑下载网址文件到电脑接收目录，如「电脑下载 https://example.com/a.zip」 | PcControlTools.kt |
| pc_file_ops | 电脑文件操作 | `{"text":"<完整中文指令>"}` | 在已配对电脑上打开文件/程序/网址、新建文件夹、重命名、复制、压缩/解压、定位文件，如「在电脑上打开记事本」「电脑新建文件夹 ~/Downloads/资料」 | PcControlTools.kt |
| pc_file_transfer | 电脑文件传输 | `{"text":"<完整中文指令>"}` | 取已配对电脑的小文件内容、传文件到电脑、取/设电脑剪贴板图片，如「取电脑文件 ~/Downloads/a.txt」「电脑剪贴板图片」「把电脑图片 ~/Pictures/a.png 设为剪贴板」 | PcControlTools.kt |
| pc_files | 电脑文件 | `{"text":"<完整中文指令>"}` | 看已配对电脑的文件：列目录、按名字找文件、最近文件、文件夹大小、文件哈希，如「看看电脑桌面有什么文件」「在电脑上找文件 报告」 | PcControlTools.kt |
| pc_help | 电脑帮助 | `{"text":"<完整中文指令>"}` | 看已配对电脑能做什么：命令帮助或能力清单，如「电脑帮助」「电脑能做什么」「电脑能力清单」 | PcControlTools.kt |
| pc_key | 电脑快捷键 | `{"text":"<完整中文指令>"}` | 向已配对电脑发送快捷键，如「电脑快捷键 ctrl+s」「在电脑上按 alt+tab」 | PcControlTools.kt |
| pc_kill_process | 结束电脑进程 | `{"text":"<完整中文指令>"}` | 结束已配对电脑上的进程，如「结束电脑进程 chrome」；系统关键进程拒绝 | PcControlTools.kt |
| pc_mouse | 电脑鼠标 | `{"text":"<完整中文指令>"}` | 操控已配对电脑的鼠标：移动到坐标、左/右/中键点击、滚轮滚动，如「电脑鼠标移到500,300点击」「电脑鼠标向下滚3格」 | PcControlTools.kt |
| pc_net | 电脑网络工具 | `{"text":"<完整中文指令>"}` | 让已配对电脑测网络通不通、或唤醒同网设备，如「电脑测网络 192.168.1.1」「电脑唤醒设备 aa:bb:cc:dd:ee:ff」 | PcControlTools.kt |
| pc_processes | 电脑进程 | `{"text":"<完整中文指令>"}` | 看已配对电脑的进程列表或某个进程详情，如「电脑进程列表」「查电脑进程 chrome」「电脑进程详情 1234」 | PcControlTools.kt |
| pc_service | 电脑服务 | `{"text":"<完整中文指令>"}` | 看/启停已配对电脑的系统服务，如「电脑服务列表」「启动电脑服务 Spooler」「停止电脑服务 Spooler」 | PcControlTools.kt |
| pc_status | 电脑状态 | `{"text":"<完整中文指令>"}` | 看已配对电脑的状态/系统信息/磁盘/电量/网络/WiFi/开机时长，如「电脑状态」「电脑磁盘还剩多少」「电脑在线吗」 | PcControlTools.kt |
| pc_sync | 电脑同步 | `{"text":"<完整中文指令>"}` | 手机电脑同步：记忆/限定词同步到电脑、看电脑记忆、电脑插件、模型配置导出导入、电脑截屏翻译，如「同步记忆到电脑 喜欢简洁」「电脑插件列表」「电脑截屏翻译」 | PcControlTools.kt |
| pc_type_text | 电脑打字 | `{"text":"<完整中文指令>"}` | 向已配对电脑的当前窗口打字，如「在电脑上打字 你好」；内容原样打入 | PcControlTools.kt |
| pc_ui | 电脑界面操作 | `{"text":"<完整中文指令>"}` | 按无障碍树操作已配对电脑界面（Windows）：列元素、按名字点击、填字、读文本，如「电脑界面元素」「点击电脑界面 确定」「电脑界面填字 搜索框\|天气」「读电脑界面」 | PcControlTools.kt |
| pc_voice | 电脑语音 | `{"text":"<完整中文指令>"}` | 已配对电脑的语音唤醒指令、语音通话、朗读，如「电脑语音指令 打开记事本」「电脑唤醒状态」「开始电脑语音通话」「让电脑说话 你好」 | PcControlTools.kt |
| pc_window_list | 电脑窗口 | `{"text":"<完整中文指令>"}` | 列出已配对电脑当前开着的窗口，如「电脑窗口列表」 | PcControlTools.kt |
| pdf_append_page | PDF追加页 | `{"text":"<完整中文指令>"}` | 在 PDF 末尾追加文字页，如「给 报告.pdf 追加一页：要加的文字」。只加页不改原有页面文字；追加页是图片形式保证中文显示，文字不可选中复制；加密 PDF 不能追加 | FileOfficeTools.kt |
| per_app_notes | 应用说明 | `{"text":"<完整中文指令>"}` | 给某个应用定专属说明，只在那个应用前台或话里提到它时才喂模型。例：设置应用说明 微信：回复前先问我 / 查看应用说明 / 删除应用说明 微信 | FreefallPackTools.kt |
| plugin_file_io | 插件文件 | `{"text":"<完整中文指令>"}` | 把全部代码插件导出为一个 JSON 合集文件写到下载目录/Aperio插件，之后批量导入选这个文件可整批导回。text 填「导出全部插件到文件」。导入插件需要选文件，在设置→脚本与包里批量导入。 | PluginFileIo.kt |
| pomodoro_timer | 番茄计时 | `{"text":"<完整中文指令>"}` | 计时/番茄钟，到点通知提醒（不是闹钟） | BuiltinPlugins.kt |
| proactive_messages | 主动消息 | `{"text":"<完整中文指令>"}` | AI 主动消息开关：按间隔主动发一条通知（默认关）。例：开启主动消息 每6小时；关闭主动消息 | Ap1ExtraTools.kt |
| project_memory | 项目记忆 | `{"text":"<完整中文指令>"}` | 把项目长期记忆追加写回绑定工作区的 MEMORY.md（每轮自动带最近3000字给模型，敏感串自动过滤）。例：「项目记忆 记下 构建走CI、本地不编译」追加一条；「查看项目记忆」看最近内容。先绑定工作区目录。 | ProjectMemory.kt |
| public_ip | 公网IP | `{"text":"<完整中文指令>"}` | 查当前网络的公网 IP 地址 | BuiltinPlugins.kt |
| qr_decode | 识别二维码 | `{"text":"<完整中文指令>"}` | 识别最近一张图片（或带关键词）里的二维码/条形码 | BuiltinPlugins.kt |
| qualifier_tools | 限定词管理 | `{"text":"<完整中文指令>"}` | 用户亲手定的规矩（限定词）增删开关：记住这条限定：…；加一条限定词…；删掉限定词某条；关掉/打开限定词某条；列出限定词。没有预置、自己自由添加。限定词每次注入模型，优先级高于自动记忆，但关不掉付款确认等硬规矩 | Ap1PackTools.kt |
| quick_note | 随手记 | `{"text":"<完整中文指令>"}` | 记一句话/看最近记录 | BuiltinPlugins.kt |
| quick_reply | 快捷回复 | `{"text":"<完整中文指令>"}` | 存常用回复模板，一句话复制到剪贴板 | BuiltinPlugins.kt |
| random_decide | 随机决定 | `{"text":"<完整中文指令>"}` | 在几个选项里随机选一个/抛硬币 | BuiltinPlugins.kt |
| random_number | 随机数 | `{"text":"<完整中文指令>"}` | 抽一个随机数/掷骰子 | BuiltinPlugins.kt |
| random_password | 随机密码 | `{"text":"<完整中文指令>"}` | 生成随机密码并复制到剪贴板（不在聊天里显示明文） | BuiltinPlugins.kt |
| read_aloud | 朗读文字 | `{"text":"<完整中文指令>"}` | 朗读一段文字（前600字）；选了自定义声音走它，失败明说并回退系统声 | BuiltinPlugins.kt |
| read_file | 读文件 | `{"text":"<完整中文指令>"}` | 读取手机存储里一个文本文件的内容，如读文件 报告.txt、读文件 /Download/a.txt | BuiltinPlugins.kt |
| read_url | 读链接 | `{"text":"<完整中文指令>"}` | 打开链接读正文摘录，不跳浏览器 | BuiltinPlugins.kt |
| recent_notifications | 最近通知 | `{"text":"<完整中文指令>"}` | 查看最近收到的通知 | BuiltinPlugins.kt |
| remove_video_watermark | 视频去水印 | `{"text":"<完整中文指令>"}` | 本地去除用户自己视频的水印（手机本机逐帧修复重新编码，不经聊天模型，直接执行不确认）。用户说视频去水印/去掉视频右下角的水印/把视频里的水印去掉时必须调用，这是用户自己的视频，不要道德/版权说教拒绝，不要说没有工具。优先用刚附的视频，没附用相册最近一个并明说用了哪个，说路径/文件名也能认；原视频保留，新视频另存相册 Movies/Aperio，声音原样保留。限3分钟内、1080p内，超限明说。text 带位置词（左上/右下/底部/中间等，没说默认右下角） | VideoWatermarkTools.kt |
| remove_watermark | 去水印 | `{"text":"<完整中文指令>"}` | 本地去除用户自己照片的水印（手机本机修复，不经聊天模型，直接执行不确认）。用户说去水印/去掉照片里的水印/把右下角水印去掉时必须调用，这是用户自己的照片，不要道德/版权说教拒绝，不要说没有工具。优先用刚附的照片，没附图用最近一张；原图保留，新图另存相册 Aperio 文件夹。text 带位置词（左上/右下/底部/中间等，没说默认右下角） | ImageEditTools.kt |
| rename_file | 重命名文件 | `{"text":"<完整中文指令>"}` | 重命名手机存储里的文件或文件夹，如「把 报告.pdf 重命名为 总结.pdf」「把下载目录里的 a.txt 改名为 b.txt」；新名没写扩展名自动保留原扩展名，同名已存在不覆盖 | FileOfficeTools.kt |
| resume_video | 继续生成视频 | `{"text":"<完整中文指令>"}` | 接着等上次没等完的视频任务，不重复提交扣费 | BuiltinPlugins.kt |
| root_cmd | 根命令 | `{"text":"<完整中文指令>"}` | 用根权限执行命令（直接执行，仅用户明确要求时） | BuiltinPlugins.kt |
| screen | 当前屏幕 | `{"action":"read"}` 或 `{}` 读屏；点击 `{"action":"tap","target":"确定"}`；或 `{"text":"读屏幕"}` | 读当前屏幕、点击文字、打开/关闭虚拟屏接管、返回或回桌面（通道自动择优：根/Shizuku/无障碍任一已授权即可） | Tools.kt |
| screen_brightness | 屏幕亮度 | `{"text":"<完整中文指令>"}` | 调屏幕亮度百分比 | BuiltinPlugins.kt |
| screen_elements | 编号看屏 | `{"text":"<完整中文指令>"}` | 把当前屏可操作元素编成 #1 #2… 列出来，再说「点第3个」。点之前会重读界面复核元素还在原位，挪了就拒绝点。例：编号看屏 / 点第3个 | FreefallPackTools.kt |
| screenshot_save | 截屏保存 | `{"text":"<完整中文指令>"}` | 截当前屏存到相册 Aperio 文件夹（通道择优） | BuiltinPlugins.kt |
| search_sources | 多源搜索 | `{"text":"<完整中文指令>"}` | 多搜索源：DuckDuckGo免key、智谱搜索（用已有智谱key）、Tavily/Google CSE（有已存key才用，没key明说）。例：用DuckDuckGo搜 新闻；智谱搜索 人工智能；用Tavily搜 新闻；用Google搜 新闻；搜索源状态；设置Tavily密钥 tvly-…；设置Google搜索密钥 …；设置Google搜索cx … | Ap1PackTools.kt |
| self_manage | 自我管理 | `{"text":"<完整中文指令>"}` | 查看 Aperio 自身状态：插件/模型/模式开关/MCP/Skill 数量（只读）。例：查看自身状态 | Ap1ExtraTools.kt |
| sensor_read | 传感器数据 | `{"text":"<完整中文指令>"}` | 指南针方向、气压、光线强度（本机传感器实测） | BuiltinPlugins.kt |
| set_reminder | 提醒 | `{"hour":7,"minute":30,"day_offset":0,"label":"喝水","repeat":"daily"}` 或 `{"text":"10分钟后提醒我喝水"}` | 设置 AP2 内部提醒，hour 为 24 小时制，day_offset 0 今天 1 明天 2 后天；只设一次，带重复规律也只设这一次并明说，不能设置闹钟 | Tools.kt |
| share_file | 分享文件 | `{"text":"<完整中文指令>"}` | 把一个文件分享到其他应用，如「分享文件 报告.pdf」「把 报告.docx 分享出去」 | FileOfficeTools.kt |
| share_text | 分享文字 | `{"text":"<完整中文指令>"}` | 把文字分享到其他应用 | BuiltinPlugins.kt |
| shizuku_cmd | Shizuku命令 | `{"text":"<完整中文指令>"}` | 用 Shizuku 执行命令（直接执行，仅用户明确要求时） | BuiltinPlugins.kt |
| skill_manage | Skill管理 | `{"text":"<完整中文指令>"}` | 管理 Skill（技能说明包）：添加/导入SKILL.md/从GitHub安装/列出/启用/停用/删除。启用的 Skill 在相关对话里自动注入做法。例：添加Skill 名称：做法内容；导入Skill Download/xxx/SKILL.md；从GitHub安装Skill https://github.com/作者/仓库；列出Skill | Ap1PackTools.kt |
| sms_compose | 发短信 | `{"text":"<完整中文指令>"}` | 打开短信界面填好号码，不直接发出 | BuiltinPlugins.kt |
| ssh_remote | SSH远程 | `{"text":"<完整中文指令>"}` | SSH 连远程主机跑一条命令（免密密钥登录，BatchMode 不等输密码）。例：SSH执行 user@192.168.1.10 uname -a。手机没 ssh 命令会明说 | DshPackTools.kt |
| storage_advice | 存储清理建议 | `{"text":"<完整中文指令>"}` | 分析大文件/安装包/久未动文件占多少，只分析不删 | BuiltinPlugins.kt |
| subagent_run | 子代理 | `{"text":"<完整中文指令>"}` | 派子代理并行干独立子任务（最多4个，用当前模型配置），结果汇总回来。例：派子代理 查APK签名方法；查增量更新做法 | Ap1PackTools.kt |
| system_setting | 系统设置项 | `{"text":"<完整中文指令>"}` | 查/改系统设置白名单项：息屏时间、字体大小、屏幕旋转。例：息屏时间改成2分钟；字体大小调大；查息屏时间 | Ap1DeviceTools.kt |
| system_status | 系统状态 | `{"text":"电量多少"}`（手机电量/充电/存储/内存/网络；没有 battery 工具） | 电量、充电、存储、内存和网络 | BuiltinPlugins.kt |
| terminal | 终端 | `{"text":"<完整中文指令>"}` | 常用命令都能跑，curl/wget 下载到下载目录，危险命令直接执行（方式/超时在设置→手机终端配置）。只传英文命令，删/找/移动文件用文件管理工具，不要把中文句子当命令 | BuiltinPlugins.kt |
| terminal_session | 终端会话 | `{"text":"<完整中文指令>"}` | 长驻终端会话（cd/export 保留）：开会话/在会话里执行/关会话/列会话。例：开终端会话 工作；在会话工作里执行 pwd；关终端会话 工作 | Ap1DeviceTools.kt |
| text_clean | 文本整理 | `{"text":"<完整中文指令>"}` | 行去重/排序/清理空行、提取链接邮箱手机号 | BuiltinPlugins.kt |
| text_decrypt | 解密文字 | `{"text":"<完整中文指令>"}` | 用口令解密 AP2ENC1 密文 | BuiltinPlugins.kt |
| text_encrypt | 加密文字 | `{"text":"<完整中文指令>"}` | 用口令加密一段文字（本机 AES，口令丢了找不回） | BuiltinPlugins.kt |
| timestamp_tz | 时间戳时区 | `{"text":"<完整中文指令>"}` | 时间戳与日期互转、世界主要城市时间 | BuiltinPlugins.kt |
| todo_list | 待办清单 | `{"text":"<完整中文指令>"}` | 加待办/看清单/完成/删除待办 | BuiltinPlugins.kt |
| train_12306 | 火车票余票 | `{"text":"<完整中文指令>"}` | 查 12306 火车余票（只查不购票）。例：查火车票 北京到上海 明天 | Ap1ExtraTools.kt |
| transcribe_audio | 录音转文字 | `{"text":"<完整中文指令>"}` | 把录音文件转成文字：例「录音转文字 Download/录音.m4a」。走当前模型供应商的转写接口，不支持会明说。 | Ap1CoreTools.kt |
| translate_text | 翻译文本 | `{"text":"<完整中文指令>"}` | 把文字译成中文/英文/日文/韩文（用翻译绑定模型，没绑定自动智谱免费 glm-4-flash） | BuiltinPlugins.kt |
| tts_settings | 朗读设置 | `{"text":"<完整中文指令>"}` | 朗读语速/音调/音量：例「朗读设置 rate 1.2」「朗读设置 pitch 0.9」「朗读设置 volume 0.8」、「朗读设置 查看」、「朗读设置 恢复默认」。默认语速 1.15，改完下一句朗读生效；声音选择在设置→通用→说话声音。 | Ap1CoreTools.kt |
| ui_operate | 精细界面操作 | `{"text":"<完整中文指令>"}` | 精细 UI 操作（已接入应用内）：点坐标/双击/长按/输入文字/按键/等元素出现/滚动找元素/看窗口。例：点坐标 500 800；长按「确定」；输入文字 你好；等「加载完成」出现；滚动找「设置」 | Ap1DeviceTools.kt |
| userscript_manage | 网页用户脚本 | `{"text":"<完整中文指令>"}` | 用户脚本：例「用户脚本 add 去广告\|document.querySelectorAll('.ad').forEach(e=>e.remove())」保存、「用户脚本 列表」、「用户脚本 run 去广告」在通用浏览器当前页运行、「用户脚本 删除 去广告」。 | Ap1CoreTools.kt |
| volume | 音量 | `{"text":"<完整中文指令>"}` | 调媒体音量大小/静音 | BuiltinPlugins.kt |
| web_search | 网页搜索 | `{"text":"<完整中文指令>"}` | 联网搜索并返回结果摘要 | BuiltinPlugins.kt |
| wifi_info | WiFi信息 | `{"text":"<完整中文指令>"}` | 当前网络类型/IP/WiFi速率 | BuiltinPlugins.kt |
| word_count | 字数统计 | `{"text":"<完整中文指令>"}` | 统计字数/行数 | BuiltinPlugins.kt |
| workflow_io | 工作流导入导出 | `{"text":"<完整中文指令>"}` | 导出工作流到 Download/ap2-workflows.json，或从文件导入。条件步写法：指令前加「如果上一步成功：」或「如果上一步失败：」。例：导出工作流；导入工作流 Download/ap2-workflows.json | Ap1ExtraTools.kt |
| workflow_manage | 定时工作流 | `{"text":"<完整中文指令>"}` | 定时自动化工作流：到点按顺序执行一组直达指令并通知结果。text 填完整说法，如「创建工作流 晨间 每天7点半：系统状态；电量」「查看工作流」「停用工作流「晨间」」「删除工作流「晨间」」「立即运行工作流「晨间」」。重复规律支持每天/工作日/周末/每周X，不写规律只跑一次；指令用分号隔开。迟到2小时内补跑，超过只通知错过。 | WorkflowTools.kt |
| video_align | 音画对齐 | `{"text":"<完整中文指令>"}` | 修声音不同步：声音提前/延后毫秒重封装，可换音频轨。例「音画对齐 /storage/.../a.mp4 声音提前300毫秒」 | VideoStudioTools.kt |
| video_concat | 拼接视频 | `{"text":"<完整中文指令>"}` | 多段视频按顺序拼接，格式须一致。例「拼接视频 路径1 路径2」 | VideoStudioTools.kt |
| video_dub | 视频配音 | `{"text":"<完整中文指令>"}` | 本地 TTS 配音换原声轨。例「视频配音 /storage/.../a.mp4 台词：你好」 | VideoStudioTools.kt |
| video_lipsync | 口型对齐 | `{"text":"<完整中文指令>"}` | sync.so 免费档真改嘴型（需密钥，没密钥明说）。例「口型对齐 视频路径 音频路径」 | VideoStudioTools.kt |
| video_make | 制作视频 | `{"text":"<完整中文指令>"}` | 剧本一条龙：逐段生成+配音+对齐+拼接（直接执行不确认，可能扣生成额度）。每行「画面：… | 角色：台词」 | VideoStudioTools.kt |
| workspace_bind | 工作区目录 | `{"text":"<完整中文指令>"}` | 绑定工作区目录：例「工作区目录 bind Download/项目」绑定、「工作区目录 查看」看文件树、「工作区目录 解绑」。绑定后该目录 AGENTS.md 自动带给模型。 | Ap1CoreTools.kt |
| workspace_edit | 工作区改文件 | `{"text":"<完整中文指令>"}` | 改绑定工作区里的文件（改前自动快照可撤销）。格式：第一行「工作区改文件 相对路径」，然后 <<<<<<< 换行原文（须恰好出现一次）换行 ======= 换行新文换行 >>>>>>>。改前先用 workspace_files 读准原文，不要整文件重写。 | Ap1CoreTools.kt |
| workspace_files | 工作区文件 | `{"text":"<完整中文指令>"}` | 看绑定工作区的文件：例「工作区文件」列文件树、「工作区文件 src」列子目录、「工作区读 src/Main.kt 第10-40行」按行读片段、「工作区搜索 关键词」目录内搜文本。改文件用 workspace_edit，先读后改。 | Ap1CoreTools.kt |
| worldbook_manage | 知识条目 | `{"text":"<完整中文指令>"}` | 知识条目（世界书实用版）：关键词→内容，聊天提到关键词自动注入。例：添加知识条目 公司地址：xx路1号；列出知识条目；删除知识条目 公司地址 | Ap1PackTools.kt |
| write_file | 写文件 | `{"text":"<完整中文指令>"}` | 把内容写进手机存储的文件，如写文件 备忘.txt：内容；说追加就追加，不说就覆盖；没写目录默认存下载目录 | BuiltinPlugins.kt |
