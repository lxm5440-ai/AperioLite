# 电脑对话自然语言映射表：agent-chat 单独走模型代理，其余协议 kind 逐个中文说法+同义词变体，
# 复合句拆分、认不出明说、确认类未确认拒绝。跑法：python test_natural.py
import json
import os

import ap2_pc as pc
import ap2_protocol

HOME = pc.home_dir()
DESK = pc._natural_dir("桌面")

# (说法, 期望 kind, 期望参数或 None=只查 kind)
CASES = [
    # ping / status / capabilities / help
    ("电脑在吗", "ping", ""), ("电脑在线吗", "ping", ""),
    ("电脑还活着吗", "ping", ""),
    ("看下电脑状态", "status", ""), ("电脑情况怎么样", "status", ""),
    ("电脑运行情况", "status", ""), ("看看电脑", "status", ""),
    ("电脑支持哪些功能", "capabilities", ""),
    ("电脑有什么能力", "capabilities", ""),
    ("帮助", "help", ""), ("怎么用", "help", ""),
    ("你能做什么", "help", ""), ("指令列表", "help", ""),
    # batch / shell / 结构化
    ("批量执行 ping、status", "batch", None),
    ("一起执行 看状态、截屏", "batch", None),
    ("执行命令 echo 你好", "shell", "echo 你好"),
    ("运行命令 dir", "shell", "dir"),
    ("保存文件到电脑 a.txt|aGVsbG8=", "file-put", "a.txt|aGVsbG8="),
    ("把文件存到电脑 b.txt|eA==", "file-put", "b.txt|eA=="),
    ("导出模型配置", "model-config-export", ""),
    ("模型配置导出", "model-config-export", ""),
    ('导入模型配置 {"model":"x"}', "model-config-import", '{"model":"x"}'),
    # 文件浏览/传输
    ("列一下桌面文件", "list", DESK), ("桌面有什么", "list", DESK),
    ("下载里有什么", "list", pc._natural_dir("下载")),
    ("看看文档文件夹里有什么", "list", pc._natural_dir("文档")),
    ("列出文件", "list", HOME), ("有哪些文件", "list", HOME),
    ("把 /tmp/test.txt 发到手机", "file-get", "/tmp/test.txt"),
    ("把test.txt发我", "file-get", os.path.join(HOME, "test.txt")),
    ("~/a/b.pdf 传过来", "file-get", "~/a/b.pdf"),
    ("把桌面上的报告.pdf发给我", "file-get",
     os.path.join(DESK, "报告.pdf")),
    ("我要桌面上的a.txt", "file-get", os.path.join(DESK, "a.txt")),
    ("下载 https://example.com/a.zip", "download",
     "https://example.com/a.zip"),
    ("把这个链接下载到电脑 https://example.com/b.txt", "download",
     "https://example.com/b.txt"),
    # 打开/定位
    ("打开微信", "open", "WeChat"), ("启动记事本", "open", "notepad"),
    ("打开计算器", "open", "calc"), ("运行任务管理器", "open", "taskmgr"),
    ("打开桌面", "open", DESK),
    ("打开a.txt", "open", os.path.join(HOME, "a.txt")),
    ("定位文件a.txt", "reveal", os.path.join(HOME, "a.txt")),
    ("a.txt在哪个文件夹", "reveal", os.path.join(HOME, "a.txt")),
    ("打开a.txt所在文件夹", "reveal", os.path.join(HOME, "a.txt")),
    # 剪贴板
    ("剪贴板里有什么", "clipboard-get", ""),
    ("复制了什么", "clipboard-get", ""),
    ("复制到剪贴板：你好世界", "clipboard-set", "你好世界"),
    ("把你好复制到剪贴板", "clipboard-set", "你好"),
    ("清空剪贴板", "clipboard-set", "clear"),
    ("剪贴板图片", "clipboard-image", ""),
    ("把a.png设为剪贴板图片", "clipboard-image",
     os.path.join(HOME, "a.png")),
    # 进程/服务/窗口
    ("看进程", "processes", ""), ("哪些程序在跑", "processes", ""),
    ("后台程序", "processes", ""),
    ("查进程1234", "process-info", "1234"),
    ("微信进程详情", "process-info", "微信"),
    ("结束进程微信", "kill-process", "微信"),
    ("关掉记事本", "kill-process", "notepad"),
    ("强制关闭QQ", "kill-process", "QQ"),
    ("有哪些窗口", "window-list", ""), ("当前窗口", "window-list", ""),
    ("服务列表", "services", ""), ("有哪些服务", "services", ""),
    ("启动ssh服务", "service-control", "start|ssh"),
    ("停止docker服务", "service-control", "stop|docker"),
    ("重启print服务", "service-control", "restart|print"),
    # 截屏/媒体/音量/亮度
    ("截屏", "screenshot", ""), ("查看桌面", "screenshot", ""),
    ("看屏幕", "screenshot", ""), ("当前画面", "screenshot", ""),
    ("截屏翻译", "screenshot-translate", ""),
    ("翻译屏幕", "screenshot-translate", ""),
    ("音量多少", "volume", ""), ("音量调大", "volume", "up"),
    ("声音大一点", "volume", "up"), ("音量调小", "volume", "down"),
    ("静音", "volume", "mute"), ("取消静音", "volume", "unmute"),
    ("音量调到50", "volume", "50"),
    ("声音开到百分之三十", "volume", "30"),
    ("音量开到最大", "volume", "100"),
    ("亮度多少", "brightness", ""), ("调亮一点", "brightness", "up"),
    ("屏幕太亮了", "brightness", "down"), ("亮度调到80", "brightness", "80"),
    ("下一首", "media", "next"), ("切歌", "media", "next"),
    ("上一首", "media", "prev"), ("暂停播放", "media", "play-pause"),
    ("继续播放", "media", "play-pause"), ("停止播放", "media", "stop"),
    # 通知/打字/键鼠/界面
    ("弹个通知：开会了", "notify", "AP2|开会了"),
    ("在电脑上提醒我喝水", "notify", "AP2|喝水"),
    ("输入你好世界", "type-text", "你好世界"),
    ("打字：hello", "type-text", "hello"),
    ("按ctrl+c", "key", "ctrl+c"), ("按下alt+tab", "key", "alt+tab"),
    ("按回车", "key", "enter"), ("关闭窗口", "key", "alt+f4"),
    ("切换窗口", "key", "alt+tab"), ("显示桌面", "key", "win+d"),
    ("鼠标左键点击", "mouse", "click left"),
    ("右键点击", "mouse", "click right"),
    ("鼠标移到100,200", "mouse", "move-click 100 200"),
    ("向下滚动", "mouse", "scroll -3"), ("向上滚动", "mouse", "scroll 3"),
    ("界面元素", "ui-tree", ""), ("有哪些按钮", "ui-tree", ""),
    ("点击确定按钮", "ui-click", "确定"),
    ("点一下保存", "ui-click", "保存"),
    ("在用户名框填张三", "ui-set-text", "用户名|张三"),
    ("把搜索框填成天气", "ui-set-text", "搜索|天气"),
    ("读一下窗口文字", "ui-read", ""), ("界面上写了什么", "ui-read", ""),
    # 系统信息
    ("系统信息", "sysinfo", ""), ("电脑配置", "sysinfo", ""),
    ("内存多大", "sysinfo", ""),
    ("磁盘还剩多少", "disk", ""), ("硬盘空间", "disk", ""),
    ("C盘空间还剩多少", "disk", ""),
    ("电量多少", "battery", ""), ("还剩多少电", "battery", ""),
    ("网络怎么样", "network", ""), ("网速多少", "network", ""),
    ("IP地址是多少", "network", ""), ("能上网吗", "network", ""),
    ("连的什么WiFi", "wifi", ""), ("无线网状态", "wifi", ""),
    ("ping一下192.168.1.1", "net-ping", "192.168.1.1"),
    ("开机多久了", "uptime", ""), ("电脑运行了多久", "uptime", ""),
    # 电源
    ("关机", "shutdown", ""), ("关掉电脑", "shutdown", ""),
    ("重启电脑", "restart", ""), ("重新启动", "restart", ""),
    ("取消关机", "shutdown-cancel", ""), ("别关机", "shutdown-cancel", ""),
    ("锁屏", "lock", ""), ("锁定电脑", "lock", ""),
    ("睡眠", "sleep", ""), ("让电脑睡眠", "sleep", ""),
    ("网络唤醒 aa:bb:cc:dd:ee:ff", "wake", "aa:bb:cc:dd:ee:ff"),
    # 文件操作
    ("找文件报告", "file-search", "报告"),
    ("在电脑里找发票", "file-search", "发票"),
    ("搜索文件合同", "file-search", "合同"),
    ("算a.txt的哈希", "file-hash", os.path.join(HOME, "a.txt")),
    ("a.txt的md5校验值", "file-hash",
     os.path.join(HOME, "a.txt") + "|md5"),
    ("桌面文件夹多大", "dir-size", DESK),
    ("下载占多少空间", "dir-size", pc._natural_dir("下载")),
    ("最近文件", "recent-files", None),
    ("最近3天改了什么文件", "recent-files", HOME + "|3"),
    ("压缩a.txt", "zip", os.path.join(HOME, "a.txt")),
    ("把a.txt打包成zip", "zip", os.path.join(HOME, "a.txt")),
    ("解压a.zip", "unzip", os.path.join(HOME, "a.zip")),
    ("新建文件夹照片备份", "mkdir", os.path.join(HOME, "照片备份")),
    ("在桌面新建文件夹工作", "mkdir", os.path.join(DESK, "工作")),
    ("把a.txt改名为b.txt", "rename",
     os.path.join(HOME, "a.txt") + "|" + os.path.join(HOME, "b.txt")),
    ("把a.txt复制到下载", "copy-file",
     os.path.join(HOME, "a.txt") + "|" + pc._natural_dir("下载")),
    ("把a.txt移到回收站", "trash-file", os.path.join(HOME, "a.txt")),
    ("删除文件a.txt", "delete-file", os.path.join(HOME, "a.txt")),
    ("把a.txt删掉", "delete-file", os.path.join(HOME, "a.txt")),
    # 浏览器
    ("打开浏览器", "browser-open", "https://www.bing.com"),
    ("启动浏览器", "browser-open", "https://www.bing.com"),
    ("打开www.example.com", "browser-open", "www.example.com"),
    ("用浏览器打开https://example.com", "browser-open",
     "https://example.com"),
    ("搜一下天气预报", "browser-search", "天气预报"),
    ("百度一下怎么做饭", "browser-search", "怎么做饭"),
    ("上网搜新闻", "browser-search", "新闻"),
    ("搜索人工智能", "browser-search", "人工智能"),
    ("抓取网页https://example.com", "browser-fetch",
     "https://example.com"),
    ("读取网页内容https://example.com", "browser-fetch",
     "https://example.com"),
    # 语音/记忆/插件/clash
    ("小欧小欧截屏", "voice-command", "小欧小欧截屏"),
    ("语音唤醒开着吗", "voice-wake-status", ""),
    ("唤醒监听状态", "voice-wake-status", ""),
    ("开始语音通话", "voice-call-start", ""),
    ("结束通话", "voice-call-stop", ""),
    ("通话状态", "voice-call-status", ""),
    ("朗读你好世界", "voice-speak", "你好世界"),
    ("念一下这段话", "voice-speak", "这段话"),
    ("记住我喜欢喝茶", "memory-put", "memory|我喜欢喝茶"),
    ("添加限定词：不要啰嗦", "memory-put", "qualifier|不要啰嗦"),
    ("电脑记住了什么", "memory-get", ""),
    ("记忆列表", "memory-list", ""),
    ("电脑插件有哪些", "plugin-list", ""),
    ("运行插件备份", "plugin-run", "备份"),
    ("clash状态", "clash", "status"), ("启动clash", "clash", "start"),
    ("关闭clash", "clash", "stop"), ("更新订阅", "clash", "update"),
    ("开系统代理", "clash", "proxy-on"),
    ("关系统代理", "clash", "proxy-off"),
    ("测连通", "clash", "test"), ("更新核心", "clash", "update-core"),
    # 口语变体（第二轮扫）
    ("帮我打开微信", "open", "WeChat"), ("请截屏", "screenshot", ""),
    ("打开浏览器搜天气", "browser-search", "天气"),
    ("声音太小了", "volume", "down"), ("屏幕太暗了", "brightness", "up"),
    ("关了微信", "kill-process", "WeChat"),
    ("微信关掉", "kill-process", "WeChat"),
    ("电脑卡不卡", "status", ""), ("哪个程序最占内存", "processes", ""),
    ("看下桌面", "screenshot", ""),
    ("搜一下桌面上的报告", "file-search", "报告"),
    ("把电脑锁上", "lock", ""), ("锁一下屏", "lock", ""),
    ("提醒我三点开会", "notify", "AP2|三点开会"),
    ("新建一个文件夹叫照片", "mkdir", os.path.join(HOME, "照片")),
    ("把照片文件夹压缩", "zip", os.path.join(HOME, "照片")),
    ("结束notepad进程", "kill-process", "notepad"),
    ("系统服务有哪些", "services", ""), ("电脑ip多少", "network", ""),
    ("看一下窗口", "window-list", ""),
    ("读一下屏幕上的字", "ui-read", ""),
    ("朗读一下你好", "voice-speak", "你好"),
    ("运行备份插件", "plugin-run", "备份"),
    ("clash开着吗", "clash", "status"),
    ("更新一下订阅", "clash", "update"),
    ("代理开着吗", "clash", "status"),
    ("微信还在运行吗", "process-info", "微信"),
    ("不要关机了", "shutdown-cancel", ""),
    # 上下文承接说法（无路径/指代词，参数在执行层承接上一结果）
    ("把文件发给我", "file-get", ""), ("把截屏发给我", "file-get", ""),
    ("把刚才的发给我", "file-get", ""), ("发送刚才的", "file-get", ""),
    ("再发一次", "file-get", ""), ("我要刚才的", "file-get", ""),
    ("把刚压缩的发给我", "file-get", ""),
    ("打开刚才那个", "open", ""), ("打开截图", "open", ""),
    ("查看刚才的", "open", ""), ("删掉刚才的", "delete-file", ""),
    ("删除刚才那个文件", "delete-file", ""),
    ("定位刚才的", "reveal", ""), ("算刚才的哈希", "file-hash", ""),
    ("把剪贴板图片发给我", "file-get", ""),
    # 追加口语同义词与复合句边界回归
    ("抓一下电脑屏幕", "screenshot", ""),
    ("给我看电脑画面", "screenshot", ""),
    ("屏幕快照", "screenshot", ""),
    ("打开默认浏览器", "browser-open", "https://www.bing.com"),
    ("把文件传给手机", "file-get", ""),
    ("把下载的文件发给我", "file-get", ""),
]

fails = []
covered = set()
for phrase, kind, arg in CASES:
    got = pc._parse_natural_one(phrase)
    if got is None or got[0] != kind or (arg is not None and got[1] != arg):
        fails.append((phrase, kind, arg, got))
    else:
        covered.add(kind)
for f in fails:
    print("FAIL", f)
assert not fails, "%d/%d 映射不对" % (len(fails), len(CASES))

# agent-chat 是自由对话路由；confirm/cancel 是绑定 requestId 的内部控制路由，
# 都不经过自然语言解析器，分别由设备对话与确认/停止链路测试覆盖。
covered.update({"agent-chat", "agent-chat-confirm", "agent-chat-cancel"})

# 78 kind 全覆盖断言：自然语言命令全覆盖，内部路由有独立链路测试。
all_kinds = set(ap2_protocol.KIND_NAMES)
assert len(all_kinds) == 78
missing = all_kinds - covered
assert not missing, "没中文说法的 kind: %s" % sorted(missing)
print("natural table ok: %d 说法覆盖 %d/%d kind"
      % (len(CASES), len(covered), len(all_kinds)))

# batch 参数是合法 JSON 且逐件 kind 对
kind, arg = pc._parse_natural_one("批量执行 ping、status")
assert [i["kind"] for i in json.loads(arg)] == ["ping", "status"]

# 复合句拆分逐件执行
ok, r = pc.execute("shell", "看下电脑状态，再列一下电脑桌面文件")
assert ok and "磁盘剩" in r and "not found" not in r, r
ok, r = pc.execute("shell", "电脑在吗，然后看电量")
assert "电脑在线" in r and "电量" in r or "电池" in r, r
parts = pc._split_natural("截屏；看进程；然后看磁盘")
assert len(parts) == 3, parts
assert pc._split_natural("截屏后把截屏发给我") == [
    "截屏", "把截屏发给我"]
assert pc._split_natural("打开浏览器并搜索天气") == [
    "打开浏览器", "搜索天气"]
# payload 带逗号不拆
assert pc._split_natural("输入你好，世界") == ["输入你好，世界"]

# 认不出明说可用说法、不丢 shell
ok, r = pc.execute("shell", "随便聊聊天气")
assert not ok and "没听懂" in r and "截屏" in r, r
# 纯英文真命令仍走 shell
ok, r = pc.execute("shell", "echo hello")
assert ok and "hello" in r, r
# 显式命令带中文不被自然语言误拦
# Keep this shell round-trip independent of the Windows console code page.
ok, r = pc.execute("shell", "执行命令 echo AP2_NATURAL_OK")
assert ok and "AP2_NATURAL_OK" in r, r

# 确认类未确认一律拒绝（关机/删除/结束进程/打字/锁屏）
for phrase in ("关机", "删除文件a.txt", "结束进程微信", "输入你好", "锁屏"):
    ok, r = pc.execute("shell", phrase)
    assert not ok and "确认" in r, (phrase, r)
print("test_natural ok")


# ---- 对话上下文承接：上一结果文件（真机「把截屏发给我」空路径回归）----
import base64 as _b64
import tempfile as _tf
import time as _time

_tmp = _tf.mkdtemp()
for _d in ("AP2接收", "Downloads", "Desktop"):
    os.makedirs(os.path.join(_tmp, _d))
_shot = os.path.join(_tmp, "AP2接收", "电脑截屏-1228-150000.jpg")
open(_shot, "wb").write(b"SHOTDATA")
_dl = os.path.join(_tmp, "Downloads", "报告.pdf")
open(_dl, "wb").write(b"PDFDATA")
_old = os.path.join(_tmp, "Desktop", "旧.txt")
open(_old, "w").write("old")
_now = _time.time()
os.utime(_old, (_now - 3600, _now - 3600))
os.utime(_shot, (_now - 60, _now - 60))
os.utime(_dl, (_now, _now))
_real_home = pc.home_dir
pc.home_dir = lambda: _tmp
try:
    def _send(phrase, confirmed=False):
        ok, r = pc.execute("shell", phrase, confirmed)
        return ok, (_b64.b64decode(r) if ok else r)

    # 无上下文：明说要路径+列最近文件，绝不回「文件不存在：」空路径；
    # 列完接「第一个发给我」承接最近列表
    pc._ctx_reset()
    ok, r = _send("把文件发给我")
    assert not ok and "把路径发我" in r and "报告.pdf" in r, r
    assert "文件不存在：" not in r, r
    ok, r = _send("第一个发给我")
    assert ok and r == b"PDFDATA", r
    # 新对话/重启后把截屏发给我：AP2接收里最新截屏就是它
    pc._ctx_reset()
    ok, r = _send("把截屏发给我")
    assert ok and r == b"SHOTDATA", r
    # 刚截屏→发文件/发截屏都承接；刚下载后发文件承接下载，
    # 发截屏仍走截屏槽不串
    pc._ctx_reset()
    pc._ctx_record("screenshot", "", True,
                   "电脑截屏已存：%s（8B）" % _shot)
    assert _send("把文件发给我")[1] == b"SHOTDATA"
    pc._ctx_record("download", "", True,
                   "电脑已下载到 %s（7B）" % _dl)
    assert _send("把文件发给我")[1] == b"PDFDATA"
    assert _send("把截屏发给我")[1] == b"SHOTDATA"
    assert _send("把下载的发给我")[1] == b"PDFDATA"
    # 打开刚才那个/定位/哈希解析到上一结果
    arg, err = pc._resolve_natural_arg("open", "", "打开刚才那个")
    assert err is None and arg == _dl, (arg, err)
    ok, r = pc.execute("shell", "算刚才的哈希")
    assert ok and "sha256" in r.lower(), r
    # 删除刚才的：未确认闸门保留+回显目标+文件还在；确认才删；
    # 删后不再自动承接下一个文件
    ok, r = pc.execute("shell", "删掉刚才的")
    assert not ok and "确认" in r and _dl in r and os.path.exists(_dl), r
    ok, r = pc.execute("shell", "把刚才的移到回收站")
    assert not ok and "确认" in r and os.path.exists(_dl), r
    ok, r = pc.execute("shell", "删掉刚才的", confirmed=True)
    assert ok and not os.path.exists(_dl), r
    ok, r = _send("把文件发给我")
    assert not ok and "把路径发我" in r, r
    # 真流程：file-put 收到→发给我；压缩刚才的→发给我发 zip
    pc._ctx_reset()
    ok, r = pc.execute("file-put", "笔记.txt|" +
                       _b64.b64encode(b"NOTE").decode())
    assert ok, r
    assert _send("把文件发给我")[1] == b"NOTE"
    ok, r = pc.execute("shell", "压缩刚才的")
    assert ok and ".zip" in r, r
    ok, r = _send("把文件发给我")
    assert ok and r[:2] == b"PK", r[:20]
    # 最近文件→发给我发最新；找文件→发给我发找到的；
    # 列文件→第N个承接列表（不抢上一结果）
    open(_dl, "wb").write(b"PDFDATA")
    os.utime(_dl, (_now + 10, _now + 10))
    ok, r = pc.execute("shell", "最近文件")
    assert ok and "报告.pdf" in r, r
    assert _send("把文件发给我")[1] == b"PDFDATA"
    ok, r = pc.execute("shell", "找文件旧")
    assert ok and "旧.txt" in r, r
    assert _send("把文件发给我")[1] == b"old"
    ok, r = pc.execute("shell", "列一下桌面文件，再把第一个发给我")
    assert ok and _b64.b64decode(r.splitlines()[-1]) == b"old", r
    # 复制刚才的到下载/改名承接源文件
    pc._ctx_record("download", "", True,
                   "电脑已下载到 %s（7B）" % _dl)
    ok, r = pc.execute("shell", "复制刚才的到下载")
    assert not ok and "已存在" in r, r  # 源已在下载，不覆盖假报
    ok, r = pc.execute("shell", "把刚才的复制一份")
    assert ok and "副本" in r, r
    # 结构化 file-get 空路径同样承接/明说，不回空路径
    ok, r = pc.execute("file-get", "")
    assert ok and _b64.b64decode(r), r
    pc._ctx_reset()
    ok, r = pc.execute("file-get", "")
    assert not ok and "把路径发我" in r and "文件不存在：" not in r, r
    print("test_context ok")
finally:
    pc.home_dir = _real_home
    pc._ctx_reset()
