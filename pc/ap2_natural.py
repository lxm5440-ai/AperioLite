# -*- coding: utf-8 -*-
"""电脑端自然语言指令解析与映射。

由 ap2_pc 在完成核心依赖初始化后执行到其全局命名空间，
以保持旧版 handler 与协议执行入口的兼容性。
"""
# ---------- 电脑对话自然语言 ----------
# 手机电脑对话默认 kind=shell 原文发来，中文说法不能丢给 shell（真机 /bin/sh not found）。
# 75 种 kind 逐个有中文说法（见 pc/test_natural.py 全量表）；规则按
# 「具体先于通用」排序防误判：取消关机>关机、回收站>删除、搜文件>网页搜、
# 服务启停>打开应用、关闭窗口(快捷键)>结束进程、WiFi>网络、文件夹大小>磁盘。
# 确认类（关机/删除/结束进程/打字/键鼠等）只映射 kind，确认闸门在 execute()，
# 未确认一律拒绝，不在这里放行。认不出明说可用说法，绝不丢 shell。
_NATURAL_DIRS = (("桌面", ("Desktop", "桌面")), ("下载", ("Downloads", "下载")),
                 ("文档", ("Documents", "文档")), ("图片", ("Pictures", "图片")),
                 ("音乐", ("Music", "音乐")), ("视频", ("Videos", "视频")),
                 ("用户目录", ()), ("主目录", ()), ("家目录", ()))
_APP_ALIASES = {"记事本": "notepad", "计算器": "calc", "画图": "mspaint",
                "资源管理器": "explorer", "文件管理器": "explorer",
                "任务管理器": "taskmgr", "控制面板": "control",
                "命令提示符": "cmd", "终端": "cmd", "微信": "WeChat",
                "企业微信": "WXWork", "钉钉": "DingTalk", "飞书": "Feishu",
                "浏览器": "", "谷歌浏览器": "chrome", "chrome": "chrome",
                "edge浏览器": "msedge", "火狐": "firefox",
                "word": "winword", "excel": "excel", "ppt": "powerpnt",
                "powershell": "powershell", "vscode": "code",
                "代码编辑器": "code", "设置": "ms-settings:"}
_CN_NUM = {"零": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5,
           "六": 6, "七": 7, "八": 8, "九": 9, "十": 10}


def _natural_dir(t):
    for key, names in _NATURAL_DIRS:
        if key in t:
            for n in names:
                d = os.path.join(home_dir(), n)
                if os.path.isdir(d):
                    return d
            return home_dir()  # 桌面等目录不存在时列用户目录，不报错
    return home_dir()


def _cn_number(t):
    """抽 0-100 数：50 / 百分之五十 / 五成 / 一半 / 最大 / 最小。无则 None。"""
    if "最大" in t or "最高" in t or "拉满" in t:
        return 100
    if "最小" in t or "最低" in t:
        return 0
    if "一半" in t:
        return 50
    m = re.search(r"(\d{1,3})\s*(?:%|％|成)?", t)
    if m and ("%" in t or "％" in t or "百分之" in t or "成" in t
              or re.search(r"(?:到|为|调|设|开)\s*\d", t)):
        v = int(m.group(1))
        return min(100, v * 10 if "成" in t and v <= 10 else v)
    m = re.search(r"百分之([零一二两三四五六七八九十百]+)", t)
    if m:
        s = m.group(1)
        if s == "百":
            return 100
        if "十" in s:
            a, _, b = s.partition("十")
            return (_CN_NUM.get(a, 1) if a else 1) * 10 + _CN_NUM.get(b, 0)
        return _CN_NUM.get(s)
    m = re.search(r"([一二两三四五六七八九十])成", t)
    if m:
        return _CN_NUM[m.group(1)] * 10
    return None


def _quoted(t):
    m = re.search(r"[「“\"']([^「」“”\"']+)[」”\"']", t)
    return m.group(1).strip() if m else None


def _extract_path(t):
    """抽路径/文件名：引号 > Windows/Unix/~/ 路径 > 已知目录+文件名 > 裸文件名。
    裸文件名拼用户目录（handler 的 safe_home_path 按 cwd 解析相对路径会落空）。"""
    q = _quoted(t)
    if q and ("/" in q or "\\" in q or "." in q):
        return q
    m = re.search(r"([A-Za-z]:[\\/][^\s，。；;，、]+|~/[^\s，。；;，、]+"
                  r"|/[^\s，。；;，、]+)", t)
    if m:
        return m.group(1).strip("「」\"'“”")
    for key, _names in _NATURAL_DIRS[:6]:
        m = re.search(key + r"(?:上|里|中)?(?:的)?\s*"
                      r"([^\s，。；;，、把将请帮]+\.[A-Za-z0-9]{1,8})", t)
        if m:
            return os.path.join(_natural_dir(key), m.group(1))
    m = re.search(r"([^\s，。；;，、把将请帮/\\]+\.[A-Za-z0-9]{1,8})", t)
    if m:
        name = m.group(1)
        # 域名不是文件名（example.com 走浏览器/ping，不当本地文件）
        for verb in ("定位文件", "删除文件", "所在文件夹", "打开", "压缩",
                     "解压", "删除", "删掉", "复制", "改名", "查看",
                     "看看", "搜索", "下载", "发送", "新建", "创建",
                     "备份", "校验", "检查", "读取", "保存", "移动",
                     "重命名", "定位", "算", "找", "读", "把", "将"):
            if name.startswith(verb) and "." in name[len(verb):]:
                name = name[len(verb):]
                break
        if not re.fullmatch(r"[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+", name) or \
                name.rsplit(".", 1)[-1].lower() in (
                    "txt", "pdf", "doc", "docx", "xls", "xlsx", "ppt",
                    "pptx", "zip", "rar", "7z", "png", "jpg", "jpeg",
                    "gif", "mp3", "mp4", "exe", "msi", "py", "json",
                    "md", "csv", "log", "bat", "apk", "iso"):
            return os.path.join(home_dir(), name)
    return None


def _extract_url(t):
    m = re.search(r"(https?://[^\s，。；;，、]+|www\.[^\s，。；;，、]+"
                  r"|[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+"
                  r"(?:/[^\s，。；;，、]*)?)", t)
    if not m:
        return None
    u = m.group(1).strip("「」\"'“”")
    if not u.startswith(("http", "www.")) and u.rsplit(".", 1)[-1].lower() in (
            "txt", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
            "zip", "rar", "7z", "png", "jpg", "jpeg", "gif", "mp3",
            "mp4", "exe", "msi", "py", "json", "md", "csv", "log",
            "bat", "apk", "iso"):
        return None  # a.txt 是本地文件不是网址
    return u


def _payload(t, markers):
    """取标记词后面的内容（冒号/引号优先），去尾部语气词。"""
    q = _quoted(t)
    if q:
        return q
    for mk in markers:
        i = t.find(mk)
        if i >= 0:
            rest = t[i + len(mk):].strip(" ：:，,。")
            if rest:
                return rest
    return ""


def _clean_target(s):
    s = (s or "").strip(" ：:，,。！？!?「」\"'“”")
    for suf in ("一下", "吧", "谢谢"):
        if s.endswith(suf) and len(s) > len(suf):
            s = s[:-len(suf)]
    return s.strip()


def _parse_natural_one(t):
    """一句中文说法 -> (kind, 参数)；认不出 None。75 kind 全覆盖，顺序即优先级。"""
    t = (t or "").strip().strip("。！？!?")
    if not t:
        return None
    low = t.lower()
    # 礼貌前缀剥掉再判（ payload 类在下面用原文 t 取内容，不受影响）
    core = re.sub(r"^(请|麻烦|帮我|帮忙|能不能|可以|可不可以|给我|替我)+", "", t)
    core = re.sub(r"^(把电脑|在电脑上|电脑上|电脑里|电脑)", "", core) \
        if not core.startswith(("电脑状态", "电脑情况", "电脑信息", "电脑配置",
                                "电脑插件", "电脑记忆", "电脑记", "电脑在",
                                "电脑还", "电脑运行", "电脑电量", "电脑音量", "电脑亮度",
                                "电脑屏幕", "电脑网络", "电脑磁盘")) else core

    # --- 显式命令/结构化类 ---
    for prefix in ("执行命令", "运行命令", "shell:", "shell：", "cmd:",
                   "cmd：", "命令:", "命令："):
        if low.startswith(prefix):
            return "shell", t[len(prefix):].strip(" ：:")
    if any(k in core for k in ("批量执行", "一起执行", "同时执行", "批量做")):
        rest = _payload(core, ("批量执行", "一起执行", "同时执行", "批量做"))
        items = []
        for tok in re.split(r"[、，,和跟]", rest):
            tok = tok.strip()
            if not tok:
                continue
            if tok in ap2_protocol.KIND_NAMES:
                items.append({"kind": tok, "text": ""})
            else:
                p = _parse_natural_one(tok)
                if p and p[0] != "batch":
                    items.append({"kind": p[0], "text": p[1]})
        if items:
            return "batch", json.dumps(items, ensure_ascii=False)
        return "batch", "[]"
    if "导入模型配置" in core or "导入配置" in core and "{" in t:
        i = t.find("{")
        return "model-config-import", t[i:] if i >= 0 else ""
    if any(k in core for k in ("导出模型配置", "模型配置导出", "导出配置")):
        return "model-config-export", ""
    if any(k in core for k in ("保存文件到电脑", "把文件存到电脑",
                               "文件存到电脑", "存文件到电脑")):
        rest = _payload(t, ("保存文件到电脑", "把文件存到电脑",
                            "文件存到电脑", "存文件到电脑"))
        return "file-put", rest

    # --- 语音类（唤醒词/通话/朗读/唤醒状态）---
    if core.startswith("小欧小欧"):
        return "voice-command", t
    if any(k in core for k in ("语音唤醒", "唤醒监听", "唤醒状态",
                               "唤醒开着", "唤醒开了吗")):
        return "voice-wake-status", ""
    if any(k in core for k in ("语音通话状态", "通话状态", "通话进行")):
        return "voice-call-status", ""
    if any(k in core for k in ("结束通话", "挂断", "停止通话", "结束语音")):
        return "voice-call-stop", ""
    if any(k in core for k in ("开始语音通话", "语音通话", "打电话给电脑",
                               "和电脑通话", "跟电脑通话")):
        return "voice-call-start", ""
    if any(k in core for k in ("截屏翻译", "截图翻译", "翻译屏幕",
                               "屏幕翻译", "翻译截屏")):
        return "screenshot-translate", ""
    if re.match(r"^(朗读|念一下|念|读出来|用电脑说话|电脑说)", core):
        return "voice-speak", _payload(
            t, ("朗读一下", "朗读", "念一下", "读出来", "用电脑说话",
                "电脑说", "念"))

    # --- Clash（订阅/代理；系统代理与启停分开）---
    if "clash" in low or any(k in core for k in (
            "更新订阅", "订阅更新", "系统代理", "更新核心", "测连通",
            "打开代理", "关闭代理", "启动代理", "停止代理", "代理状态",
            "代理开着")) or re.search(r"更新.{0,3}订阅", core):
        if "更新核心" in core:
            act = "update-core"
        elif "订阅" in core:
            act = "update"
        elif "系统代理" in core:
            act = "proxy-off" if any(k in core for k in
                                     ("关", "停", "取消")) else "proxy-on"
        elif any(k in core for k in ("测连通", "测一下", "测试", "通不通")):
            act = "test"
        elif any(k in core for k in ("开着吗", "状态", "怎么样")):
            act = "status"
        elif any(k in core for k in ("启动", "打开", "开启", "开")):
            act = "start"
        elif any(k in core for k in ("停止", "关闭", "关", "停")):
            act = "stop"
        elif "帮助" in core:
            act = "help"
        else:
            act = "status"
        return "clash", act

    # --- 插件 / 记忆 ---
    if any(k in core for k in ("插件列表", "有哪些插件", "插件有哪些",
                               "电脑插件", "看插件")):
        return "plugin-list", ""
    m = re.match(r"^(?:运行|跑|执行)(.+?)插件$", core)
    if m:
        return "plugin-run", _clean_target(m.group(1))
    m = re.match(r"^(?:运行|跑|执行)插件\s*(.+)$", core)
    if m:
        rest = _clean_target(m.group(1))
        name, _, arg = rest.partition(" ")
        return "plugin-run", name + ("|" + arg.strip() if arg.strip() else "")
    if any(k in core for k in ("记忆列表", "有哪些记忆")):
        return "memory-list", ""
    if any(k in core for k in ("记住了什么", "看记忆", "电脑记忆",
                               "查看记忆", "记忆内容")):
        return "memory-get", ""
    if any(k in core for k in ("添加限定词", "加限定词", "记限定词")):
        return "memory-put", "qualifier|" + _payload(
            t, ("添加限定词", "加限定词", "记限定词"))
    if any(k in core for k in ("记住", "记到电脑", "记下来", "保存记忆",
                               "添加记忆")):
        return "memory-put", "memory|" + _payload(
            t, ("记住", "记到电脑记忆", "记到电脑", "记下来",
                "保存记忆", "添加记忆"))

    # 服务启停先于电源（重启print服务≠重启电脑）
    m = re.search(r"(启动|开启|停止|关掉|关闭|重启)\s*(.+?)\s*服务", core)
    if m:
        act = {"启动": "start", "开启": "start", "停止": "stop",
               "关掉": "stop", "关闭": "stop", "重启": "restart"}[m.group(1)]
        return "service-control", "%s|%s" % (act, _clean_target(m.group(2)))
    # --- 电源（取消先于关机；关闭电脑≠关闭应用）---
    if any(k in core for k in ("取消关机", "取消重启", "别关机", "不要关机",
                               "停止关机")):
        return "shutdown-cancel", ""
    if any(k in core for k in ("关机", "关掉电脑", "关闭电脑", "把电脑关了",
                               "电脑关机")):
        return "shutdown", ""
    if any(k in core for k in ("重启", "重新启动", "重启电脑")):
        return "restart", ""
    if any(k in core for k in ("锁屏", "锁定电脑", "锁住电脑", "锁电脑",
                               "锁上", "锁一下")):
        return "lock", ""
    if any(k in core for k in ("睡眠", "休眠", "待机", "让电脑睡")):
        return "sleep", ""
    m = re.search(r"([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}", t)
    if m and any(k in core for k in ("唤醒", "开机", "wake")):
        return "wake", m.group(0)
    if "网络唤醒" in core or "远程开机" in core:
        return "wake", m.group(0) if m else ""

    # --- 剪贴板 ---
    if "剪贴板" in core and any(k in core for k in ("图片", "图")):
        if any(k in core for k in ("发给我", "传给我", "发到手机",
                                   "传到手机", "发过来", "传过来")):
            return "file-get", ""
        p = _extract_path(t)
        if any(k in core for k in ("设", "把", "复制")) and p:
            return "clipboard-image", p
        return "clipboard-image", ""
    if any(k in core for k in ("清空剪贴板", "剪贴板清空")):
        return "clipboard-set", "clear"
    if any(k in core for k in ("复制到剪贴板", "写入剪贴板", "设剪贴板",
                               "剪贴板设为", "放到剪贴板")):
        body = _payload(t, ("复制到剪贴板", "写入剪贴板", "剪贴板设为",
                            "放到剪贴板", "设剪贴板"))
        if not body:  # 「把你好复制到剪贴板」内容在动词前
            body = re.sub(r"^(请|帮我)?把", "", core)
            body = re.split(r"复制到剪贴板|写入剪贴板|放到剪贴板", body)[0]
        return "clipboard-set", _clean_target(body)
    if any(k in core for k in ("剪贴板", "复制了什么", "复制的内容")):
        return "clipboard-get", ""

    # --- 文件操作（具体动词先于列文件/打开）---
    if any(k in core for k in ("回收站", "废纸篓")) and \
            any(k in core for k in ("移", "扔", "删", "放", "丢")):
        return "trash-file", _extract_path(t) or _clean_target(
            _payload(core, ("把", "将")))
    m = re.search(r"(?:把|将)?(.+?)(?:改名为|重命名为|命名为|改成|"
                  r"改名成)(.+)$", core) or \
        re.search(r"^(?:重命名|改名)(.+?)(?:为|成)(.+)$", core)
    if m and any(k in core for k in ("改名", "重命名", "命名为")):
        old = _extract_path(m.group(1)) or _clean_target(m.group(1))
        new = _extract_path(m.group(2)) or _clean_target(m.group(2))
        if old and new and os.sep not in new and "/" not in new:
            new = os.path.join(os.path.dirname(old) or home_dir(), new)
        return "rename", "%s|%s" % (old, new)
    m = re.search(r"(?:把|将)?(.+?)(?:复制到|拷贝到|复制一份到|"
                  r"移动到|移到)(.+)$", core) or \
        re.search(r"^(?:复制|拷贝|移动)(.+?)到(.+)$", core)
    if m and ("移动" not in core and "移到" not in core or any(
            k in core for k in ("刚才", "那个", "这个", "它"))
            or _extract_path(t) or any(k in m.group(2)
                                       for k, _n in _NATURAL_DIRS)):
        # 移动只认文件语境（鼠标移到100,200 是鼠标，不是移动文件）
        kind_move = "移动" in core or "移到" in core
        src = _extract_path(m.group(1)) or _clean_target(m.group(1))
        dst_raw = _clean_target(m.group(2))
        dst = _extract_path(m.group(2)) or (
            _natural_dir(dst_raw) if any(k in dst_raw for k, _ in
                                         _NATURAL_DIRS) else
            os.path.join(home_dir(), dst_raw))
        return ("rename" if kind_move else "copy-file"), \
            "%s|%s" % (src, dst)
    m = re.search(r"(?:把|将)?(.+?)复制一份$", core) or \
        re.search(r"^复制一份(.+)$", core)
    if m:
        return "copy-file", (_extract_path(m.group(1)) or
                             _clean_target(m.group(1))) + "|"
    if any(k in core for k in ("解压", "解压缩")):
        return "unzip", _extract_path(t) or ""
    if any(k in core for k in ("压缩", "打包成zip", "打成zip", "zip一下")) \
            and not (any(k in core for k in ("发给我", "传给我",
                                             "发到手机", "传到手机"))
                     and any(k in core for k in ("刚压缩", "已压缩",
                                                 "压缩包", "压缩的"))):
        p = _extract_path(t)
        if not p:
            m = re.search(r"(?:把|将)?(.+?)(?:文件夹)?(?:压缩|打包)", core) or \
                re.search(r"压缩(.+?)(?:文件夹)?$", core)
            if m and _clean_target(m.group(1)):
                p = os.path.join(_natural_dir(core),
                                 _clean_target(m.group(1)))
        return "zip", p or ""
    if any(k in core for k in ("新建文件夹", "创建文件夹", "建个文件夹",
                               "建文件夹", "新建目录", "创建目录",
                               "新建一个文件夹", "建一个文件夹")):
        name = _payload(core, ("新建一个文件夹叫", "新建一个文件夹",
                               "建一个文件夹叫", "建一个文件夹",
                               "新建文件夹叫", "创建文件夹叫",
                               "新建文件夹", "创建文件夹", "建个文件夹",
                               "建文件夹", "新建目录", "创建目录"))
        name = _clean_target(name)
        if name and not os.path.isabs(name) and "/" not in name:
            name = os.path.join(_natural_dir(core), name)
        return "mkdir", name
    if any(k in core for k in ("哈希", "校验值", "md5", "sha1", "sha256",
                               "sha512")) and (_extract_path(t) or any(
            k in core for k in ("刚才", "那个", "这个", "它"))):
        algo = next((a for a in ("md5", "sha1", "sha512", "sha256")
                     if a in low), "")
        return "file-hash", (_extract_path(t) or "") + \
            ("|" + algo if algo else "")
    if any(k in core for k in ("所在文件夹", "在哪个文件夹", "定位文件",
                               "文件夹中显示", "打开所在位置", "定位一下")) \
            or ("定位" in core and any(k in core for k in
                                       ("刚才", "那个", "这个", "它",
                                        "下载的", "截屏", "截图",
                                        "上一个", "上次"))):
        return "reveal", _extract_path(t) or ""
    if any(k in core for k in ("删除文件", "删掉", "删了", "永久删除",
                               "把文件删")) or \
            (re.search(r"删", core) and (_extract_path(t) or any(
                k in core for k in ("刚才", "刚刚", "那个", "这个", "它",
                                    "截屏", "截图", "下载的", "上一个",
                                    "上次", "第一个", "第二个",
                                    "第三个", "最后一个")))):
        return "delete-file", _extract_path(t) or ""
    if any(k in core for k in ("最近文件", "最近改", "最近打开", "最近修改",
                               "最近动过", "新文件")) or \
            re.search(r"最近\s*\d{1,2}\s*天", core):
        days = re.search(r"最近\s*(\d{1,2})\s*天", core)
        arg = _natural_dir(core)
        if days:
            arg += "|" + days.group(1)
        return "recent-files", arg
    if any(k in core for k in ("文件夹多大", "占多少空间", "目录大小",
                               "文件夹大小", "多大空间", "占了多少")) or \
            (any(k in core for k in ("刚才", "那个", "这个"))
             and any(k in core for k in ("多大", "大小"))):
        p = _extract_path(t)
        if not p and any(k in core for k in ("刚才", "那个", "这个")):
            return "dir-size", ""
        return "dir-size", p or _natural_dir(core)
    # 发文件到手机 / 我要某文件
    if any(k in core for k in ("发到手机", "传到手机", "发送到手机",
                               "传给手机", "发给我", "传给我", "发过来",
                               "传过来", "发我", "传我", "发文件")) or \
            re.match(r"^(发送|传|发)(刚才|刚刚|那个|这个|它|文件|截屏|"
                     r"截图|上次|上一个|第.+个|最后一个)", core) or \
            re.match(r"^(再发|重新发|重发)(一次|一遍|给我)?$", core) or \
            re.search(r"(刚才|刚刚|那个|这个|它).{0,3}(发|传)(给我|到手机)",
                      core):
        return "file-get", _extract_path(t) or ""
    if re.match(r"^(我要|给我|拿一下|取一下)", core) and (
            _extract_path(t) or any(k in core for k in (
                "刚才", "刚刚", "那个", "这个", "它", "文件", "截屏",
                "截图", "第一个", "最后一个"))):
        return "file-get", _extract_path(t) or ""
    # 下载到电脑（有网址才算；「下载文件夹」是列文件）
    url = _extract_url(t)
    if url and any(k in core for k in ("下载", "下到电脑", "保存到电脑")):
        return "download", url if url.startswith("http") else "https://" + url
    m = re.search(r"(?:搜|找)(?:一下)?(?:桌面|下载|文档|图片)(?:上|里|中)"
                  r"(?:的)?(.+)$", core)
    if m:
        return "file-search", _clean_target(
            re.sub(r"(这个)?文件$", "", m.group(1)))
    # 找文件（先于网页搜索）
    if any(k in core for k in ("找文件", "搜文件", "搜索文件", "找一下",
                               "找找", "查找文件", "在电脑里找",
                               "在电脑上找", "有没有这个文件")):
        kw = _payload(core, ("找文件", "搜文件", "搜索文件", "找一下",
                             "找找", "查找文件", "在电脑里找",
                             "在电脑上找"))
        kw = _clean_target(re.sub(r"^(有没有|文件|叫)", "", kw))
        kw = re.sub(r"(这个)?文件$", "", kw)
        return "file-search", kw

    # --- 服务 / 进程 ---
    if any(k in core for k in ("服务列表", "有哪些服务", "看服务",
                               "查服务", "服务状态", "系统服务",
                               "服务有哪些")):
        kw = _payload(core, ("查服务", "看服务"))
        return "services", _clean_target(kw)
    if any(k in core for k in ("结束进程", "杀掉进程", "杀进程", "强制关闭",
                               "结束掉")):
        target = _payload(core, ("结束进程", "杀掉进程", "杀进程",
                                 "强制关闭", "结束掉"))
        return "kill-process", _clean_target(target)
    m = re.search(r"结束\s*(.+?)\s*进程", core)
    if m:
        return "kill-process", _clean_target(m.group(1))
    m = re.search(r"^(?:关了|关掉|关闭|退出)\s*(.+)$", core) or \
        re.search(r"^(.+?)(?:关掉|关了)$", core)
    if m and _clean_target(m.group(1)) not in ("窗口", "当前窗口", "电脑",
                                               "音乐", "播放", "代理"):
        target = _clean_target(m.group(1))
        return "kill-process", _APP_ALIASES.get(target.lower(), target)
    m = re.search(r"^(.+?)还在运行吗$", core)
    if m:
        return "process-info", _clean_target(m.group(1))
    if any(k in core for k in ("哪个程序", "什么程序最", "最占内存",
                               "最占cpu", "最占CPU")):
        return "processes", ""
    if any(k in core for k in ("进程详情", "进程信息", "占用多少内存",
                               "占多少内存", "cpu占用")):
        name = re.sub(r"(进程详情|进程信息|占用多少内存|占多少内存|"
                      r"cpu占用|查|看|的)", "", core, flags=re.I)
        return "process-info", _clean_target(name)
    m = re.search(r"(?:查|看)进程\s*(\S+)", core)
    if m:
        return "process-info", _clean_target(m.group(1))
    if any(k in core for k in ("进程", "哪些程序在跑", "后台程序",
                               "运行的程序", "什么程序在运行",
                               "开了哪些程序")):
        kw = _payload(core, ("进程",))
        return "processes", _clean_target(kw) if kw not in (
            "列表", "") else ""

    if any(k in core for k in ("弹个通知", "弹通知", "通知电脑",
                               "在电脑上提醒", "提醒我", "发通知")):
        body = _payload(t, ("弹个通知", "弹通知", "通知电脑",
                            "在电脑上提醒我", "在电脑上提醒",
                            "提醒我", "发通知"))
        return "notify", "AP2|" + _clean_target(body)
    # --- 窗口 / 界面元素 ---
    if any(k in core for k in ("界面元素", "窗口里有什么", "界面结构",
                               "有哪些按钮", "元素列表", "看界面")):
        kw = _payload(core, ("看界面", "界面元素"))
        return "ui-tree", _clean_target(kw)
    m = re.search(r"在(.+?)(?:框|栏|字段)(?:里)?(?:填|输入|写)(.+)$", core)
    if m:
        return "ui-set-text", "%s|%s" % (_clean_target(m.group(1)),
                                         _clean_target(m.group(2)))
    m = re.search(r"把(.+?)(?:框|栏)(?:填成|填为|改成)(.+)$", core)
    if m:
        return "ui-set-text", "%s|%s" % (_clean_target(m.group(1)),
                                         _clean_target(m.group(2)))
    if any(k in core for k in ("读窗口", "窗口文字", "界面上写了",
                               "读一下界面", "窗口里写了",
                               "屏幕上的字", "读屏幕")):
        return "ui-read", ""
    m = re.search(r"(?:点击|点一下|点)\s*(.+?)(?:按钮|按键)?$", core)
    if m and not any(k in core for k in ("鼠标", "左键", "右键", "中键")) \
            and _clean_target(m.group(1)) not in ("", "一下"):
        return "ui-click", _clean_target(m.group(1))
    if any(k in core for k in ("窗口列表", "有哪些窗口", "当前窗口",
                               "打开了哪些窗口", "开了哪些窗口",
                               "什么窗口", "看一下窗口", "看窗口")):
        return "window-list", ""

    # --- 音量 / 亮度 / 媒体 ---
    if any(k in core for k in ("取消静音", "解除静音", "恢复声音")):
        return "volume", "unmute"
    if "静音" in core:
        return "volume", "mute"
    if any(k in core for k in ("音量", "声音", "大声", "小声")):
        n = _cn_number(core)
        if n is not None:
            return "volume", str(n)
        if any(k in core for k in ("大", "高", "加")):
            return "volume", "up"
        if any(k in core for k in ("小", "低", "减")):
            return "volume", "down"
        return "volume", ""
    if any(k in core for k in ("亮度", "太亮", "太暗", "调亮", "调暗",
                               "屏幕亮", "屏幕暗")):
        n = _cn_number(core)
        if n is not None:
            return "brightness", str(n)
        if any(k in core for k in ("太暗", "调亮", "亮一点", "亮些")):
            return "brightness", "up"
        if any(k in core for k in ("太亮", "调暗", "暗一点", "暗些")):
            return "brightness", "down"
        return "brightness", ""
    if any(k in core for k in ("下一首", "下首", "切歌", "换一首")):
        return "media", "next"
    if any(k in core for k in ("上一首", "上首")):
        return "media", "prev"
    if any(k in core for k in ("停止播放", "停音乐", "关音乐", "别放了")):
        return "media", "stop"
    if any(k in core for k in ("暂停", "播放", "继续放", "放音乐",
                               "接着放")):
        return "media", "play-pause"

    # --- 通知 / 打字 / 按键 / 鼠标 ---
    m = re.search(r"(?:按|按下|快捷键)\s*"
                  r"((?:ctrl|alt|shift|win|cmd|command)\s*\+\s*\w+"
                  r"|enter|esc|tab|space|backspace|delete|home|end"
                  r"|回车|空格|退格|删除键)", core, re.I)
    if m:
        combo = m.group(1).lower().replace(" ", "")
        combo = {"回车": "enter", "空格": "space", "退格": "backspace",
                 "删除键": "delete"}.get(combo, combo)
        return "key", combo
    for phrase, combo in (("关闭窗口", "alt+f4"), ("关掉窗口", "alt+f4"),
                          ("切换窗口", "alt+tab"), ("显示桌面", "win+d"),
                          ("回到桌面", "win+d"), ("全选", "ctrl+a"),
                          ("撤销", "ctrl+z"), ("粘贴", "ctrl+v"),
                          ("保存一下", "ctrl+s"), ("按保存", "ctrl+s"),
                          ("复制一下", "ctrl+c"), ("剪切", "ctrl+x"),
                          ("查找", "ctrl+f"), ("刷新页面", "f5"),
                          ("锁屏快捷键", "win+l")):
        if phrase in core:
            return "key", combo
    if any(k in core for k in ("鼠标", "左键", "右键", "中键", "滚动",
                               "滚一下", "向上滚", "向下滚")):
        xy = re.search(r"(\d+)\s*[,，\s]\s*(\d+)", core)
        if xy and any(k in core for k in ("移", "到", "点击", "点")):
            return "mouse", "move-click %s %s" % xy.groups()
        if "右键" in core:
            return "mouse", "click right"
        if "中键" in core:
            return "mouse", "click middle"
        if any(k in core for k in ("滚动", "滚")):
            n = _cn_number(core)
            steps = n if n and n <= 50 else 3
            if any(k in core for k in ("向下", "往下", "下滚")):
                steps = -steps
            return "mouse", "scroll %d" % steps
        return "mouse", "click left"
    if re.match(r"^(输入|打字|键入|打上|写上)", core):
        return "type-text", _payload(t, ("输入", "打字", "键入",
                                         "打上", "写上"))

    # --- 系统信息类 ---
    if any(k in core for k in ("wifi", "WiFi", "无线网", "无线网络")):
        return "wifi", ""
    m = re.search(r"ping\s*(?:一下)?\s*([A-Za-z0-9._-]+)", low)
    if m or any(k in core for k in ("通不通", "延迟多少", "测延迟")):
        host = m.group(1) if m else (url or "")
        return "net-ping", host
    if any(k in core for k in ("磁盘", "硬盘", "存储空间", "剩余空间",
                               "空间还剩", "c盘", "C盘", "容量还剩")):
        return "disk", ""
    if any(k in core for k in ("电池", "电量", "还剩多少电", "充电")):
        return "battery", ""
    if any(k in core for k in ("网络", "网速", "ip地址", "IP地址",
                               "联网", "能上网")) or \
            re.search(r"(?<![a-z])ip(?![a-z])", low):
        return "network", ""
    if any(k in core for k in ("开机时长", "运行了多久", "运行多久",
                               "开了多久", "开机多久", "开机时间")):
        return "uptime", ""
    if any(k in core for k in ("系统信息", "电脑配置", "配置", "什么系统",
                               "硬件", "电脑信息", "内存多大", "cpu",
                               "CPU", "处理器", "显卡")):
        return "sysinfo", ""
    if any(k in core for k in ("支持哪些", "有什么能力", "功能列表",
                               "能力列表", "支持什么功能")):
        return "capabilities", ""
    if any(k in core for k in ("帮助", "能做什么", "会什么", "指令",
                               "怎么用", "有什么功能", "用法")):
        return "help", ""

    # --- 浏览器 / 打开 / 搜索 ---
    if url and any(k in core for k in ("抓取", "抓网页", "读取网页",
                                       "网页内容", "读网页")):
        return "browser-fetch", url
    if any(k in core for k in ("打开浏览器", "开浏览器", "启动浏览器",
                               "浏览器打开")):
        m = re.search(r"浏览器(?:搜一下|搜|搜索)(.+)$", core)
        if m:
            return "browser-search", _clean_target(m.group(1))
        return "browser-open", url or "https://www.bing.com"
    if url and any(k in core for k in ("打开", "访问", "上", "去")):
        return "browser-open", url
    if any(k in core for k in ("上网搜", "网上搜", "浏览器搜", "百度一下",
                               "谷歌一下", "必应搜")):
        kw = _payload(core, ("上网搜一下", "上网搜", "网上搜一下",
                             "网上搜", "浏览器搜一下", "浏览器搜",
                             "百度一下", "谷歌一下", "必应搜"))
        return "browser-search", _clean_target(kw)
    if re.search(r"(打开|查看|看看|看一下|启动)(刚才|刚刚|那个|这个|它|"
                 r"截屏|截图|下载的|第[一二三四五六七八九十\d]+个|"
                 r"最后一个)", core) or \
            re.search(r"把(刚才|刚刚|那个|这个|它|截屏|截图|文件|"
                      r"第[一二三四五六七八九十\d]+个|最后一个)"
                      r"(文件|图)?(打开|查看)", core) or \
            re.match(r"^(第[一二三四五六七八九十\d]+个|最后一个)"
                     r"(文件)?(打开|查看)$", core) or \
            re.match(r"^(刚才|刚刚|截屏|截图|下载的|那个|这个|上一个)"
                     r".{0,4}(打开|查看)$", core):
        return "open", _extract_path(t) or ""
    # 列文件（桌面文件先于截屏；查看桌面是截屏在下面）
    if not core.startswith(("打开", "启动")) and any(
            k in core for k in ("桌面文件", "桌面有什么", "桌面上有什么",
                               "下载里有什么", "下载文件夹", "文档里有什么",
                               "图片里有什么", "列一下", "列出", "文件列表",
                               "有哪些文件", "文件夹里有什么", "看看文件",
                               "显示文件", "浏览文件", "有什么文件")):
        return "list", _natural_dir(core)
    if any(k in core for k in ("截屏", "截图", "截个图", "抓屏", "屏幕快照", "电脑画面", "电脑屏幕", "桌面截图",
                               "屏幕截图", "查看桌面", "看桌面", "看看桌面",
                               "桌面什么样", "当前画面", "看屏幕",
                               "查看屏幕", "拍屏", "屏幕上是什么",
                               "现在屏幕", "看下桌面", "看一下桌面",
                               "看下屏幕", "看一下屏幕")):
        return "screenshot", ""
    m = re.match(r"^(打开|启动|运行|开启|开一下|开)\s*(.+)$", core)
    if m:
        target = _clean_target(m.group(2))
        target = re.sub(r"(应用|软件|程序|app)$", "", target,
                        flags=re.I).strip()
        if target in ("浏览器", "默认浏览器", "网页浏览器", "上网浏览器", ""):
            return "browser-open", "https://www.bing.com"
        if target.lower() in _APP_ALIASES:
            alias = _APP_ALIASES[target.lower()]
            return ("browser-open", "https://www.bing.com") if not alias \
                else ("open", alias)
        if any(k == target or target == k + "文件夹"
               for k, _ in _NATURAL_DIRS):
            return "open", _natural_dir(target)
        p = _extract_path(t)
        return "open", p or target
    if re.match(r"^(搜索|搜一下|查一下|搜)\s*\S", core):
        kw = _payload(core, ("搜索", "搜一下", "查一下", "搜"))
        return "browser-search", _clean_target(kw)
    if any(k in core for k in ("在吗", "在线吗", "活着吗", "还活着",
                               "通了吗", "连上了吗")):
        return "ping", ""
    if any(k in core for k in ("状态", "怎么样", "电脑情况", "运行情况",
                               "看下电脑", "看看电脑", "电脑如何",
                               "卡不卡", "卡吗")):
        return "status", ""
    if any(k in core for k in ("文件", "目录", "文件夹", "有什么",
                               "看看", "浏览")):
        return "list", _natural_dir(core)
    return None


# ---------- 对话上下文承接：上一结果文件 ----------
# 真机：「截屏」后说「把截屏发给我」回「文件不存在：」空路径——
# 自然语言层只映射 kind、参数为空，execute 又不记上一结果。
# 这里中央记：execute 成功后按 kind 把结果文件记进 _CTX
# （截屏/下载/收到/压缩等分槽 + 最近/搜索/列文件的结果列表），
# 无路径或说「刚才那个/它/第N个/截屏/下载的」时承接上一结果；
# 找不到明说要路径并列最近文件（列完记成列表，接「第一个发给我」）。
# 删除/回收站等确认类只解析目标，确认闸门照旧在 execute()。
_CTX_LOCK = threading.Lock()
_CTX = {"last": "", "label": "", "files": [], "files_label": "",
        "slots": {}}
_ANAPHOR_WORDS = ("刚才", "刚刚", "上一个", "上次", "那个", "这个", "它",
                  "刚截的", "刚下载的", "刚收到的", "刚压缩的",
                  "刚解压的", "刚复制的", "刚找到的", "下载的",
                  "最近的", "最新的", "截屏", "截图", "文件", "图",
                  "图片", "压缩包")


def _ctx_remember(paths, label, slot=None, as_last=True, as_files=False):
    paths = [os.path.abspath(os.path.expanduser(x)) for x in paths
             if x and os.path.exists(os.path.expanduser(x))]
    if not paths:
        return
    with _CTX_LOCK:
        if as_files:
            _CTX["files"] = paths[:50]
            _CTX["files_label"] = label
        if as_last:
            _CTX["last"] = paths[0]
            _CTX["label"] = label
        if slot:
            _CTX["slots"][slot] = paths[0]


def _ctx_forget(path):
    if not path:
        return
    path = os.path.abspath(os.path.expanduser(path))
    with _CTX_LOCK:
        if _CTX["last"] == path:
            _CTX["last"] = ""
            _CTX["label"] = ""
        _CTX["files"] = [x for x in _CTX["files"] if x != path]
        _CTX["slots"] = {k: v for k, v in _CTX["slots"].items()
                         if v != path}


def _ctx_reset():
    with _CTX_LOCK:
        _CTX.update({"last": "", "label": "", "files": [],
                     "files_label": "", "slots": {}})


def _recent_disk_files(limit=5):
    """最近文件候选：AP2接收/下载/桌面顶层按修改时间新→旧。"""
    seen, out = set(), []
    for d in (recv_dir(), _natural_dir("下载"), _natural_dir("桌面")):
        try:
            names = os.listdir(d)
        except Exception:
            continue
        for n in names:
            if n.startswith(".download-"):
                continue
            f = os.path.join(d, n)
            rp = os.path.realpath(f)
            if rp in seen or not os.path.isfile(f):
                continue
            seen.add(rp)
            try:
                out.append((os.path.getmtime(f), f))
            except OSError:
                pass
    out.sort(reverse=True)
    return [f for _t, f in out[:limit]]


def _latest_screenshot_on_disk():
    """电脑重启/新对话后槽里没截屏：AP2接收里最新的电脑截屏就是它。"""
    try:
        cands = [os.path.join(recv_dir(), n)
                 for n in os.listdir(recv_dir())
                 if n.startswith("电脑截屏-")
                 and os.path.isfile(os.path.join(recv_dir(), n))]
    except Exception:
        return ""
    if not cands:
        return ""
    return max(cands, key=lambda f: os.path.getmtime(f))


def _ctx_pick(hint=None, index=None, need_file=False):
    """按提示挑上一结果：(路径, 说明)；挑不到 ("", "")。
    index=第N个（0起，-1=最后一个）；hint=screenshot/download/
    received/clipboard/image/recent。"""
    with _CTX_LOCK:
        last, label = _CTX["last"], _CTX["label"]
        files = [x for x in _CTX["files"] if os.path.exists(x)]
        files_label = _CTX["files_label"]
        slots = dict(_CTX["slots"])
    def usable(p):
        return p and os.path.exists(p) and \
            (not need_file or os.path.isfile(p))
    if index is not None:
        if files and -len(files) <= index < len(files):
            p = files[index]
            return (p, files_label or "上一结果") if usable(p) else ("", "")
        if index in (0, -1) and usable(last):
            return last, label
        return "", ""
    if hint == "screenshot":
        p = slots.get("screenshot") or _latest_screenshot_on_disk()
        return (p, "刚截屏") if usable(p) else ("", "")
    if hint in ("download", "received", "clipboard"):
        p = slots.get(hint, "")
        return (p, label or "上一结果") if usable(p) else ("", "")
    if hint == "image":
        for p in (last, slots.get("screenshot", ""),
                  slots.get("clipboard", "")) + tuple(files):
            if usable(p) and os.path.splitext(p)[1].lower() in (
                    ".png", ".jpg", ".jpeg", ".gif", ".bmp", ".webp"):
                return p, label or "上一张图"
        p = _latest_screenshot_on_disk()
        return (p, "刚截屏") if usable(p) else ("", "")
    if hint == "recent":
        if usable(last):
            return last, label
        if files and usable(files[0]):
            return files[0], files_label or "最近文件"
        return "", ""
    return (last, label) if usable(last) else ("", "")


def _no_ctx_msg(what="发"):
    """承接不到：明说要路径+列最近文件；列出的记成列表，
    用户接着说「第一个发给我」就能承接。绝不回空路径报错。"""
    recent = _recent_disk_files(5)
    if recent:
        _ctx_remember(recent, "最近文件", as_last=False, as_files=True)
        lines = ["还不知道要%s哪个文件（这次对话还没产生或找到文件，"
                 "没有可承接的上一结果）。把路径发我，如"
                 "「把桌面上的a.txt发给我」；最近的文件有这些，"
                 "说「第一个发给我」也行：" % what]
        for i, f in enumerate(recent, 1):
            lines.append("%d. %s（%s）" % (
                i, f, time.strftime(
                    "%m-%d %H:%M", time.localtime(os.path.getmtime(f)))))
        return "\n".join(lines)
    return ("还不知道要%s哪个文件（这次对话还没产生或找到文件，"
            "最近也没找到文件）。把路径发我，如"
            "「把桌面上的a.txt发给我」。" % what)


_RESULT_PATH_RULES = (
    # (kind, 结果正则, 说明, 槽)
    ("screenshot", r"电脑截屏已存：(.+?)（[^（）]*）", "刚截屏",
     "screenshot"),
    ("download", r"电脑已下载到 (.+?)（[^（）]*）", "刚下载", "download"),
    ("file-put", r"电脑已收到 (.+)$", "刚收到的文件", "received"),
    ("zip", r"已压缩 \d+ 个文件到 (.+?)（[^（）]*）", "刚压缩的", None),
    ("unzip", r"已解压 \d+ 个文件到 (.+)$", "刚解压的文件夹", None),
    ("mkdir", r"已建文件夹：(.+)$", "刚建的文件夹", None),
    ("rename", r"已改名：.+ → (.+)$", "改名后的文件", None),
    ("copy-file", r"已复制到 (.+?)（[^（）]*）", "刚复制的文件", None),
    ("clipboard-image", r"剪贴板图片已存：(.+?)（[^（）]*）",
     "剪贴板图片", "clipboard"),
)


def _ctx_record(kind, text, ok, result):
    """execute 成功后记上一结果文件；失败/确认拒绝不记。
    解析不到路径就跳过，绝不因记上下文拖垮主功能。"""
    if not ok:
        return
    try:
        result = str(result or "")
        if kind in ("delete-file", "trash-file"):
            _ctx_forget(text.strip())
            return
        if kind == "recent-files":
            paths = [m.group(1).strip() for m in re.finditer(
                r"^\d\d-\d\d \d\d:\d\d\s+\S+\s+(.+)$",
                result, re.M)]
            paths = [x for x in paths if os.path.exists(x)]
            if paths:
                _ctx_remember(paths, "最近文件里最新的",
                              slot="recent", as_files=True)
            return
        if kind == "file-search":
            paths = [ln.strip() for ln in result.splitlines()
                     if os.path.exists(ln.strip())]
            if paths:
                _ctx_remember(
                    paths, "刚找到的文件" if len(paths) == 1
                    else "搜索结果第一个", as_files=True)
            return
        if kind == "list":
            lines = result.splitlines()
            if lines and os.path.isdir(lines[0].strip()):
                base = lines[0].strip()
                entries = [os.path.join(base, ln.rstrip("/"))
                           for ln in lines[1:]
                           if ln and not ln.startswith("（共")]
                entries = [x for x in entries if os.path.exists(x)]
                if entries:  # 列文件只记列表供「第N个」，不抢上一结果
                    _ctx_remember(entries, "刚列出的文件",
                                  as_last=False, as_files=True)
            return
        for k, pat, label, slot in _RESULT_PATH_RULES:
            if kind == k or (kind in ("voice-command",
                                      "screenshot-translate")
                             and k == "screenshot"):
                m = re.search(pat, result, re.M)
                if m and os.path.exists(m.group(1).strip()):
                    if kind == "rename":
                        _ctx_forget(text.split("|")[0].strip())
                    _ctx_remember([m.group(1).strip()], label, slot=slot)
                    return
        if kind in ("file-get", "open", "reveal", "file-hash",
                    "dir-size", "clipboard-image"):
            p = text.split("|")[0].strip()
            if p and os.path.exists(os.path.expanduser(p)):
                _ctx_remember([p], "刚才那个文件")
    except Exception:
        pass


def _phrase_index(t):
    """第N个/最后一个 -> 0起下标；无则 None。"""
    if "最后一个" in t or "最后那个" in t:
        return -1
    m = re.search(r"第([一二三四五六七八九十\d]+)个", t)
    if not m:
        return None
    s = m.group(1)
    if s.isdigit():
        return int(s) - 1
    if s == "十":
        return 9
    if "十" in s:
        a, _, b = s.partition("十")
        return (_CN_NUM.get(a, 1) if a else 1) * 10 + \
            _CN_NUM.get(b, 0) - 1
    return _CN_NUM.get(s, 1) - 1


def _phrase_hint(t):
    if any(k in t for k in ("截屏", "截图")):
        return "screenshot"
    if "剪贴板" in t:
        return "clipboard"
    if any(k in t for k in ("刚下载", "下载的", "下载下来")):
        return "download"
    if any(k in t for k in ("刚收到", "收到的")):
        return "received"
    if any(k in t for k in ("最近的", "最近文件", "最新的")):
        return "recent"
    if any(k in t for k in ("图片", "把图", "这张图", "那张图")):
        return "image"
    return None


def _is_anaphor_target(target):
    """参数是不是指代词而非真路径（空/刚才的/~/刚才的/第二个…）。"""
    target = (target or "").strip()
    if not target:
        return True
    if os.path.exists(os.path.expanduser(target)):
        return False
    base = os.path.basename(target.rstrip("/\\"))
    if base in _ANAPHOR_WORDS or target in _ANAPHOR_WORDS:
        return True
    if re.fullmatch(r"第[一二三四五六七八九十\d]+个(文件|图)?", base):
        return True
    return any(k in base for k in (
        "刚才", "刚刚", "那个文件", "这个文件", "下载的文件",
        "移到回收站", "所在文件夹"))


_CTX_KINDS = {"file-get": ("发", True), "open": ("打开", False),
              "reveal": ("定位", False), "delete-file": ("删", True),
              "trash-file": ("移到回收站", False),
              "zip": ("压缩", False), "unzip": ("解压", True),
              "file-hash": ("算哈希", True),
              "dir-size": ("看大小", False),
              "clipboard-image": ("设剪贴板图片", True)}


def _resolve_natural_arg(kind, arg, phrase):
    """无路径/指代词承接上一结果。返回 (参数, 错误文案或 None)。
    真路径原样放行；确认类只解析目标，闸门仍在 execute()。"""
    if kind in ("copy-file", "rename"):
        src, _, dst = (arg or "").partition("|")
        if _is_anaphor_target(src):
            p, _label = _ctx_pick(_phrase_hint(phrase),
                                  _phrase_index(phrase))
            if not p:
                return arg, _no_ctx_msg("复制" if kind == "copy-file"
                                        else "改名")
            src = p
        if _is_anaphor_target(dst):
            p, _label = _ctx_pick()
            if p and os.path.isdir(p):
                dst = os.path.join(p, os.path.basename(src))
            elif kind == "copy-file" and not dst:
                stem, ext = os.path.splitext(src)
                dst = stem + "-副本" + ext
                i = 2
                while os.path.exists(dst):
                    dst = "%s-副本%d%s" % (stem, i, ext)
                    i += 1
        if kind == "rename" and os.path.isdir(dst):
            dst = os.path.join(dst, os.path.basename(src))
        return src + "|" + dst, None
    if kind not in _CTX_KINDS:
        return arg, None
    what, need_file = _CTX_KINDS[kind]
    target, sep, rest = (arg or "").partition("|")
    if not _is_anaphor_target(target):
        return arg, None
    # 剪贴板图片发给我：槽里没有就先把剪贴板图片存下来再发
    if kind == "file-get" and _phrase_hint(phrase) == "clipboard" \
            and not _ctx_pick("clipboard", need_file=True)[0]:
        ok, _r = execute("clipboard-image", "", False)
        if not ok:
            return arg, _r
    p, _label = _ctx_pick(_phrase_hint(phrase), _phrase_index(phrase),
                          need_file=need_file)
    if not p:
        # 上一结果是文件夹但要发单个文件：明说，不回空路径
        last, _l = _ctx_pick(_phrase_hint(phrase),
                             _phrase_index(phrase))
        if last and os.path.isdir(last) and need_file:
            return arg, ("刚才的是文件夹：%s，%s只处理单个文件；"
                         "说「压缩刚才的」打成 zip 再发" % (last, what))
        if kind == "file-get":
            # 没有上一张截屏/下载结果可承接时，不让用户猜路径：
            # 直接列出最近文件，用户可说「发第一个」或报文件名。
            try:
                recent_ok, recent_text = _execute_inner(
                    "recent-files", _natural_dir(phrase), False)
            except Exception as exc:
                recent_ok, recent_text = False, str(exc)
            if recent_ok and recent_text:
                return arg, (_no_ctx_msg(what) + "\n最近文件：\n" +
                    str(recent_text) + "\n可以说「把第一个发给我」或指定文件名。")
        return arg, _no_ctx_msg(what)
    return p + (sep + rest if sep else ""), None


_NATURAL_HELP = (
    "这句我没听懂，没执行。可以这样说：看下电脑状态、电脑在吗、"
    "列一下桌面文件、截屏、看进程、磁盘、电量、网络、WiFi、开机多久、"
    "打开微信/记事本、打开浏览器、搜一下关键词、找文件报告、"
    "把桌面上的a.txt发到手机、截屏后说把截屏发给我/把文件发给我（承接上一结果）、打开刚才那个、下载网址、音量调大/静音、亮度调暗、"
    "下一首、暂停、锁屏、关机（要确认）、结束进程微信、"
    "复制到剪贴板：你好、剪贴板里有什么、最近文件、压缩某文件、"
    "新建文件夹名字、clash状态/更新订阅、记住某事、朗读你好；"
    "要跑真命令请以「执行命令 」开头。")


def _split_natural(t):
    """复合句拆分；payload 类（打字/通知/记忆/朗读/剪贴板/填框/命令）
    内容里可能带逗号，不拆。"""
    if re.match(r"^(请|帮我)?(执行命令|运行命令|shell|cmd|输入|打字|键入|"
                r"弹个通知|通知电脑|提醒我|记住|朗读|念|复制到剪贴板|"
                r"批量执行|一起执行)", t, re.I) or "填" in t and "框" in t:
        return [t]
    # 「截屏后把截屏发给我」这类结果承接句：只在明确的
    # 电脑动作词后拆“后”，避免把“下班后/之后再说”误切。
    staged = re.sub(
        r"(截屏|截图|抓屏|下载文件|下载|打开浏览器|列出文件|列一下文件)后(?=(?:把|将|发|传|打开|查看|继续|再|然后))",
        r"\1；", t)
    parts = []
    for stage in (staged,):
        parts.extend(x.strip(" ，,。") for x in re.split(
            r"[；;\\n]|，?再|，?然后|，?并且|，?并|，?顺便|，?还有|，?接着|，?同时|，?之后",
            stage) if x.strip(" ，,。"))
    return parts or [t]


def _do_natural(text, confirmed):
    """自然语言入口：复合句拆分逐件执行；认不出明说。返回 None 表示不是自然语言、走 shell。"""
    t = (text or "").strip()
    if not any('一' <= c <= '鿿' for c in t):
        return None  # 纯英文/符号当真命令
    parts = _split_natural(t)
    parsed = [_parse_natural_one(x) for x in parts]
    if not any(parsed):
        return False, _NATURAL_HELP
    lines = []
    ok_all = True
    for part, item in zip(parts, parsed):
        if item is None:
            ok_all = False
            lines.append("「%s」没听懂，跳过" % part)
            continue
        if item[0] == "shell":
            # 显式命令直达 shell 闸门（危险词确认在 _execute_inner），
            # 不再回自然语言解析防中文命令被误拦
            if any(d in item[1].lower() for d in DANGEROUS) \
                    and not confirmed:
                ok, res = False, "危险命令未在 AP2 确认，已拒绝执行"
            else:
                rc, out = run_cmd(item[1], shell=True,
                                  timeout=SHELL_TIMEOUT)
                out = out.strip()
                if len(out) > OUTPUT_MAX:
                    out = out[:OUTPUT_MAX - 100] + (
                        "\n…（输出太长已截断，共 %d 字）" % len(out))
                ok, res = rc == 0, out or ("退出码 %s" % rc)
        else:
            arg, ctx_err = _resolve_natural_arg(item[0], item[1], part)
            if ctx_err is not None:
                ok, res = False, ctx_err
            elif item[0] in CONFIRM_REQUIRED and not confirmed \
                    and arg != item[1]:
                # 承接了上一结果又是要确认的操作：闸门照旧拒绝，
                # 并回显目标文件，用户确认时知道删/动的是哪个
                ok, res = False, ("%s未在 AP2 确认，已拒绝（目标：%s）"
                                  % (CONFIRM_REQUIRED[item[0]],
                                     arg.split("|")[0]))
            else:
                ok, res = execute(item[0], arg, confirmed)
        ok_all = ok_all and ok
        lines.append(str(res))
    return ok_all, "\n".join(lines)


def execute(kind, text, confirmed=False):
    kind = (kind or "").strip()
    text = text or ""
    try:
        if kind in CONFIRM_REQUIRED and not confirmed:
            return False, "%s未在 AP2 确认，已拒绝" % CONFIRM_REQUIRED[kind]
        ok, result = _execute_inner(kind, text, bool(confirmed))
        _ctx_record(kind, text, ok, result)
    except subprocess.TimeoutExpired:
        ok, result = False, "执行超时，已停止（%s）" % kind
    except Exception as e:
        ok, result = False, "执行失败（%s）：%s" % (kind, e)
    # 日志只记类型和成败：命令原文可能带密码/令牌，不落盘
    log("execute %s -> %s" % (kind, "ok" if ok else "fail"))
    return ok, result


