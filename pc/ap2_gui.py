#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""AP 电脑端 v2.2 界面：新界面 + 手机遥控执行层接回。
聊天/模型/记忆/联网/文件工具/手机连接/78种协议kind/内置Clash。模型是主、工具辅助；
结果简短，过程不上屏。密钥 Windows 上用系统 DPAPI 加密存本机。"""
import base64, hashlib, html, json, os, platform, re, secrets, shutil, socket
import sys, threading, time, urllib.parse, urllib.request, xml.etree.ElementTree as ET

# Reuse the live ap2_pc entry module when the GUI is launched by ap2_pc.py.
_main = sys.modules.get("__main__")
if str(getattr(_main, "__file__", "")).lower().endswith("ap2_pc.py"):
    sys.modules.setdefault("ap2_pc", _main)

import ap2_pc as pc_core
import ap2_decision
import ap2_desktop_tools
import ap2_discovery
import hmac
import ap2_mcp
import ap2_updater
import ap2_hotkey
import ap2_remote_desktop
import ap2_transport
from ap2_pc import (LAN_PORT, REMOTE_STATUS, VERSION, clash_manager,
                    execute, start_remote_background)
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HOME_PATH = Path.home()
PAIR_PORT = 18766  # 兼容配对/遥控独立端口，避免与 LanServer(8765) 冲突
# 安装到 Program Files 后程序目录不可写；配置统一放用户可写目录。
DATA_DIR = Path(pc_core.DATA_DIR)
DATA_DIR.mkdir(parents=True, exist_ok=True)
BASE = Path(sys.executable).parent if getattr(sys, "frozen", False) else Path(__file__).parent
CFG_PATH = DATA_DIR / "ap_pc_config.json"
MEM = DATA_DIR / "ap_pc_memory.json"
CHATS = DATA_DIR / "ap_pc_chats.json"
DEVICE_CHATS = DATA_DIR / "ap_pc_device_chats.json"
_DEVICE_CHAT_LOCK = threading.Lock()
_DEVICE_CHAT_CANCEL_LOCK = threading.Lock()
_DEVICE_CHAT_ACTIVE = {}
_DEVICE_CHAT_FINISHED = {}
_DEVICE_CHAT_CANCELLED = {}
_DEVICE_CHAT_PENDING = {}
_DEVICE_CHAT_CONFIRM_PREFIX = "AP2_CONFIRM_REQUIRED:"
MCP_CFG = DATA_DIR / "ap_pc_mcp.json"
# 兼容便携版：首次升级到安装版时迁移原程序目录中的本地数据。
for _name in ("ap_pc_config.json", "ap_pc_memory.json",
              "ap_pc_chats.json", "ap_pc_device_chats.json", "ap_pc_mcp.json"):
    _old = BASE / _name
    _new = DATA_DIR / _name
    if not _new.exists() and _old.is_file():
        try:
            shutil.copy2(_old, _new)
        except OSError:
            pass

PRESETS = {
    "智谱 GLM": ("https://open.bigmodel.cn/api/paas/v4", "glm-4-flash", ["聊天", "工具"]),
    "DeepSeek": ("https://api.deepseek.com/v1", "deepseek-chat", ["聊天", "工具", "长文本"]),
    "硅基流动": ("https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-7B-Instruct", ["聊天", "图片"]),
    "OpenAI": ("https://api.openai.com/v1", "gpt-4o-mini", ["聊天", "工具", "图片"]),
    "自定义接口": ("", "", ["聊天"]),
}
SYSTEM = ("你是 AP 电脑端助手。直接办、简短答。需要实时信息就用工具查一次，"
          "查到就给结果，不要整屏贴网页原文，不要长篇解释卡点，失败自动换方法。"
          "地址给可复制纯文本。追问承接上下文。付款、下单、转账最后一步必须等用户确认。")

def load_json(p, default):
    try:
        return json.loads(p.read_text(encoding="utf-8"))
    except Exception:
        return default

def save_json(p, data):
    tmp = p.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False, indent=1), encoding="utf-8")
    os.replace(tmp, p)

# ---------- 密钥存储：Windows DPAPI 加密，其它系统本地混淆兜底 ----------
def _dpapi(data: bytes, protect: bool):
    import ctypes
    from ctypes import wintypes
    class Blob(ctypes.Structure):
        _fields_ = [("cbData", wintypes.DWORD), ("pbData", ctypes.POINTER(ctypes.c_char))]
    buf = ctypes.create_string_buffer(data, len(data))
    src = Blob(len(data), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char)))
    dst = Blob()
    fn = ctypes.windll.crypt32.CryptProtectData if protect else ctypes.windll.crypt32.CryptUnprotectData
    if not fn(ctypes.byref(src), None, None, None, None, 0, ctypes.byref(dst)):
        raise OSError("DPAPI 失败")
    try:
        return ctypes.string_at(dst.pbData, dst.cbData)
    finally:
        ctypes.windll.kernel32.LocalFree(dst.pbData)

def _local_key():
    seed = f"{platform.node()}|{HOME_PATH}|ap-pc".encode()
    return hashlib.sha256(seed).digest()

def encrypt_secret(text: str) -> str:
    if not text:
        return ""
    raw = text.encode()
    if sys.platform == "win32":
        return "dpapi:" + base64.b64encode(_dpapi(raw, True)).decode()
    key = _local_key()
    return "local:" + base64.b64encode(bytes(b ^ key[i % len(key)] for i, b in enumerate(raw))).decode()

def decrypt_secret(text: str) -> str:
    if not text:
        return ""
    try:
        if text.startswith("dpapi:"):
            return _dpapi(base64.b64decode(text[6:]), False).decode()
        if text.startswith("local:"):
            raw = base64.b64decode(text[6:]); key = _local_key()
            return bytes(b ^ key[i % len(key)] for i, b in enumerate(raw)).decode()
    except Exception:
        return ""
    return text  # 旧版明文，读出来后保存时自动转加密

def load_cfg():
    cfg = load_json(CFG_PATH, {})
    base = {"preset": "智谱 GLM", "base_url": PRESETS["智谱 GLM"][0],
            "model": PRESETS["智谱 GLM"][1], "api_key": "",
            "tools": {"web": True, "file": True, "system": True},
            "theme": "浅色", "font_size": "标准",
            "sync": {"chats": True, "memory": True, "files": False},
            "remote_execute": True, "phone_name": "", "phone_token": "",
            "phone_last_sync": ""}
    base.update(cfg)
    base["tools"] = {**{"web": True, "file": True, "system": True}, **cfg.get("tools", {})}
    base["sync"] = {**{"chats": True, "memory": True, "files": False}, **cfg.get("sync", {})}
    if cfg.get("api_key_enc"):
        base["api_key"] = decrypt_secret(cfg["api_key_enc"])
    return base

def save_cfg(cfg):
    data = dict(cfg)
    key = data.pop("api_key", "")
    data["api_key_enc"] = encrypt_secret(key)
    save_json(CFG_PATH, data)

# ---------- 工具 ----------
def http_get(url, timeout=20):
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 AP-PC"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read().decode("utf-8", "ignore")

def strip_tags(s):
    s = re.sub(r"(?is)<(script|style).*?</\1>", " ", s or "")
    s = re.sub(r"(?s)<[^>]+>", " ", s)
    return re.sub(r"\s+", " ", html.unescape(s)).strip()

def _search_bing(q):
    url = "https://www.bing.com/search?format=rss&q=" + urllib.parse.quote(q)
    root = ET.fromstring(http_get(url))
    out = []
    for item in root.iter("item"):
        title = (item.findtext("title") or "").strip()
        link = (item.findtext("link") or "").strip()
        desc = strip_tags(item.findtext("description") or "")
        if title and link:
            out.append(f"{title}\n{desc[:160]}\n{link}")
        if len(out) >= 8:
            break
    return out

def _search_ddg(q):
    url = "https://html.duckduckgo.com/html/?q=" + urllib.parse.quote(q)
    page = http_get(url)
    out = []
    for m in re.finditer(r'class="result__a"[^>]*href="([^"]+)"[^>]*>(.*?)</a>', page):
        link = html.unescape(m.group(1))
        mm = re.search(r"uddg=([^&]+)", link)
        if mm:
            link = urllib.parse.unquote(mm.group(1))
        out.append(f"{strip_tags(m.group(2))}\n{link}")
        if len(out) >= 8:
            break
    return out

def tool_web_search(q):
    """必应 RSS 优先，失败/为空自动换 DuckDuckGo；都失败才说明。"""
    errors = []
    for fn in (_search_bing, _search_ddg):
        try:
            out = fn(q)
            if out:
                return "\n\n".join(out)
            errors.append(f"{fn.__name__} 无结果")
        except Exception as e:
            errors.append(f"{fn.__name__}: {e}")
    return "没搜到结果（两个搜索源都失败：" + "；".join(errors) + "）"

def tool_web_fetch(url):
    host = (urllib.parse.urlparse(url).hostname or "").lower()
    if host in ("169.254.169.254", "metadata.google.internal"):
        return "这个地址是云服务器内部地址，没打开"
    return strip_tags(http_get(url))[:6000]

def _parse_github_trending_html(page):
    lines, seen = [], set()
    for block in re.split(r'class="Box-row"', page or "")[1:]:
        m = re.search(r'<h2[^>]*>\s*<a[^>]+href="/([\w.-]+/[\w.-]+)"', block)
        if not m or m.group(1) in seen:
            continue
        seen.add(m.group(1))
        d = re.search(r'<p class="col-9[^"]*">\s*(.*?)\s*</p>', block, re.S)
        desc = strip_tags(d.group(1)) if d else ""
        lines.append(f"{m.group(1)} {desc}\nhttps://github.com/{m.group(1)}")
        if len(lines) >= 15:
            break
    return lines


def _parse_github_trending_feed(payload):
    try:
        data = json.loads(payload)
        items = data.get("items", [])
    except Exception:
        return []
    lines, seen = [], set()
    for item in items[:30]:
        title = str(item.get("title") or "").strip()
        url = str(item.get("url") or "")
        match = re.search(r"(?:^|\s)([\w.-]+/[\w.-]+)(?:$|\s)", title)
        if not match:
            match = re.search(r"github\.com/([\w.-]+/[\w.-]+)", url)
        if not match:
            continue
        name = match.group(1)
        if name.lower() in seen:
            continue
        seen.add(name.lower())
        desc = (item.get("content_text") or item.get("summary") or
                strip_tags(item.get("content_html") or "")).strip()
        lines.append(f"{name} {desc[:240]}\nhttps://github.com/{name}")
        if len(lines) >= 15:
            break
    return lines


def tool_github_trending():
    errors = []
    try:
        primary = _parse_github_trending_html(http_get("https://github.com/trending", timeout=20))
        if primary:
            return "GitHub Trending · 来源：GitHub 官方网页\n" + "\n\n".join(primary)
        errors.append("官方页面结构无法识别")
    except Exception as e:
        errors.append("官方网页：" + str(e))
    try:
        backup = _parse_github_trending_feed(
            http_get("https://githubtrending.today/feed.json", timeout=20))
        if backup:
            return ("GitHub Trending · 来源：备用网页 githubtrending.today（日榜，非官方；" 
                    "数据按 CC BY 4.0 注明来源）\n" + "\n\n".join(backup))
        errors.append("备用网页源无可解析项目")
    except Exception as e:
        errors.append("备用网页：" + str(e))
    return "GitHub Trending 暂时获取失败：" + "；".join(errors)

def safe_path(p):
    return Path(os.path.expandvars(os.path.expanduser(p or "~"))).resolve()

_SYSTEM_DIRS = ["/etc", "/usr", "/bin", "/sbin", "/boot", "/sys", "/proc",
                "c:\\windows", "c:\\program files", "c:\\program files (x86)"]
def _is_system_path(p: Path):
    s = str(p).lower().replace("/", "\\") if sys.platform == "win32" else str(p)
    return any(s == d or s.startswith(d + ("\\" if sys.platform == "win32" else "/"))
               for d in _SYSTEM_DIRS)

def tool_file_list(p="~"):
    d = safe_path(p)
    if not d.is_dir():
        return f"不是文件夹：{d}"
    items = sorted(d.iterdir(), key=lambda x: (not x.is_dir(), x.name.lower()))[:200]
    return "\n".join(("📁 " if x.is_dir() else "📄 ") + x.name for x in items) or "空文件夹"

def tool_file_read(p):
    f = safe_path(p)
    if not f.is_file():
        return f"文件不存在：{f}"
    if f.stat().st_size > 512 * 1024:
        return "文件太大，只读 512KB 以内"
    return f.read_text(encoding="utf-8", errors="ignore")[:8000]

def tool_file_write(p, content):
    f = safe_path(p)
    if _is_system_path(f):
        return f"这是系统目录，没写入以免误伤系统：{f}。换个普通文件夹再写"
    f.parent.mkdir(parents=True, exist_ok=True)
    f.write_text(content, encoding="utf-8")
    return f"已写入 {f}（{len(content)} 字）"

def tool_system_info():
    import shutil
    du = shutil.disk_usage(HOME_PATH)
    return (f"{platform.node()} {platform.system()} {platform.release()}\n"
            f"时间 {time.strftime('%Y-%m-%d %H:%M')}\n"
            f"磁盘剩余 {du.free//2**30}GB / 共 {du.total//2**30}GB")

class Memory:
    def __init__(self):
        self.items = load_json(MEM, [])
    def put(self, text):
        if text and text not in self.items:
            self.items.append(text); save_json(MEM, self.items)
        return f"已记住（共 {len(self.items)} 条）"
    def list(self):
        return "\n".join(f"- {x}" for x in self.items) or "暂无记忆"
    def clear(self):
        self.items = []; save_json(MEM, self.items)
    def context(self):
        return ("\n长期记忆：\n" + self.list()) if self.items else ""

MEMORY = Memory()
TOOLS = [
    {"type": "function", "function": {"name": "web_search", "description": "联网搜索", "parameters": {"type": "object", "properties": {"q": {"type": "string"}}, "required": ["q"]}}},
    {"type": "function", "function": {"name": "web_fetch", "description": "打开网页读正文", "parameters": {"type": "object", "properties": {"url": {"type": "string"}}, "required": ["url"]}}},
    {"type": "function", "function": {"name": "github_trending", "description": "GitHub今日热门项目", "parameters": {"type": "object", "properties": {}}}},
    {"type": "function", "function": {"name": "file_list", "description": "列文件夹", "parameters": {"type": "object", "properties": {"path": {"type": "string"}}}}},
    {"type": "function", "function": {"name": "file_read", "description": "读文本文件", "parameters": {"type": "object", "properties": {"path": {"type": "string"}}, "required": ["path"]}}},
    {"type": "function", "function": {"name": "file_write", "description": "写文本文件", "parameters": {"type": "object", "properties": {"path": {"type": "string"}, "content": {"type": "string"}}, "required": ["path", "content"]}}},
    {"type": "function", "function": {"name": "system_info", "description": "电脑状态和时间", "parameters": {"type": "object", "properties": {}}}},
    {"type": "function", "function": {"name": "process_list", "description": "查看电脑正在运行的进程，可按关键词筛选", "parameters": {"type": "object", "properties": {"q": {"type": "string"}}}}},
    {"type": "function", "function": {"name": "process_info", "description": "查看指定进程或 PID 的详细信息", "parameters": {"type": "object", "properties": {"target": {"type": "string"}}, "required": ["target"]}}},
    {"type": "function", "function": {"name": "window_list", "description": "列出当前桌面窗口及标题", "parameters": {"type": "object", "properties": {}}}},
    {"type": "function", "function": {"name": "browser_open", "description": "在电脑默认浏览器打开用户指定的网址", "parameters": {"type": "object", "properties": {"url": {"type": "string"}}, "required": ["url"]}}},
    {"type": "function", "function": {"name": "clipboard_get", "description": "读取电脑当前剪贴板文本，仅在用户明确要求时使用", "parameters": {"type": "object", "properties": {}}}},
    {"type": "function", "function": {"name": "screenshot", "description": "截取电脑当前桌面并保存到 AP 接收目录，返回文件位置", "parameters": {"type": "object", "properties": {}}}},
    {"type": "function", "function": {"name": "file_search", "description": "在电脑指定目录按文件名搜索", "parameters": {"type": "object", "properties": {"q": {"type": "string"}}, "required": ["q"]}}},
    {"type": "function", "function": {"name": "memory_put", "description": "记住一条长期记忆", "parameters": {"type": "object", "properties": {"text": {"type": "string"}}, "required": ["text"]}}},
]
TOOL_GROUP = {"web_search": "web", "web_fetch": "web", "github_trending": "web",
              "file_list": "file", "file_read": "file", "file_write": "file",
              "file_search": "file",
              "system_info": "system", "process_list": "system",
              "process_info": "system", "window_list": "system",
              "browser_open": "system", "clipboard_get": "system",
              "screenshot": "system", "memory_put": None}

def _pc_tool(kind, text=""):
    """把已存在且经过手机遥控协议测试的 Windows/桌面能力接入 PC Agent；
    统一保留执行成功标志，避免把失败的命令描述成已完成。"""
    ok, result = pc_core.execute(kind, text, False)
    return ("已完成：" if ok else "未完成：") + str(result)

DISPATCH = {
    "web_search": lambda a: tool_web_search(a.get("q", "")),
    "web_fetch": lambda a: tool_web_fetch(a.get("url", "")),
    "github_trending": lambda a: tool_github_trending(),
    "file_list": lambda a: tool_file_list(a.get("path", "~")),
    "file_read": lambda a: tool_file_read(a.get("path", "")),
    "file_write": lambda a: tool_file_write(a.get("path", ""), a.get("content", "")),
    "system_info": lambda a: tool_system_info(),
    "process_list": lambda a: _pc_tool("processes", a.get("q", "")),
    "process_info": lambda a: _pc_tool("process-info", a.get("target", "")),
    "window_list": lambda a: _pc_tool("window-list"),
    "browser_open": lambda a: _pc_tool("browser-open", a.get("url", "")),
    "clipboard_get": lambda a: _pc_tool("clipboard-get"),
    "screenshot": lambda a: _pc_tool("screenshot"),
    "file_search": lambda a: _pc_tool("file-search", a.get("q", "")),
    "memory_put": lambda a: MEMORY.put(a.get("text", "")),
}
MCP_REGISTRY = ap2_mcp.McpRegistry(MCP_CFG)
JUST_USED_TOOLS = []

def _pc_capabilities_summary():
    mcp_tools = MCP_REGISTRY.openai_tools()
    by_grp = {}
    for t in TOOLS:
        n = t["function"]["name"]
        g = TOOL_GROUP.get(n) or "core"
        by_grp.setdefault(g, []).append(n)
    lines = [f"PC 端当前共 {len(TOOLS) + len(mcp_tools)} 个工具："]
    for g, names in by_grp.items():
        lines.append(f"- {g}：{len(names)} 个（" + "、".join(names[:8]) + (" 等" if len(names) > 8 else "") + "）")
    if mcp_tools:
        lines.append(f"- mcp：{len(mcp_tools)} 个动态工具（" + "、".join(t["function"]["name"] for t in mcp_tools[:6]) + "）")
    else:
        lines.append("- mcp：暂无已启用动态工具（支持 STDIO 与 HTTP）")
    return "\n".join(lines)

# 补充桌面原生开发/运维能力与 76 种可执行 pc_core 工具（不重复注册）
_existing_names = {t["function"]["name"] for t in TOOLS}
for _t in ap2_desktop_tools.EXTRA_TOOLS:
    if _t["function"]["name"] not in _existing_names:
        TOOLS.append(_t)
        _existing_names.add(_t["function"]["name"])
TOOL_GROUP.update(ap2_desktop_tools.EXTRA_TOOL_GROUP)
DISPATCH.update(ap2_desktop_tools.build_extra_dispatch(
    _pc_tool, MEMORY.list, _pc_capabilities_summary
))

PAY_WORDS = ("付款", "支付", "下单", "转账", "checkout", "pay_now")

def all_catalog_tools(cfg):
    return ap2_discovery.build_catalog(
        TOOLS,
        MCP_REGISTRY.openai_tools(),
        tool_groups=TOOL_GROUP,
        group_switches=cfg.get("tools", {}),
    )

def enabled_tools(cfg, user_text="", pick_limit=None):
    catalog = all_catalog_tools(cfg)
    if not user_text:
        return catalog
    return ap2_discovery.pick(
        user_text, catalog, keep_names=JUST_USED_TOOLS,
        pick_limit=pick_limit or ap2_discovery.DEFAULT_PICK_LIMIT,
    )

def _chat_request(cfg, messages, use_tools, stream, tools_override=None):
    url = cfg["base_url"].rstrip("/") + "/chat/completions"
    body = {"model": cfg["model"], "messages": messages, "stream": stream}
    if use_tools:
        tools = tools_override if tools_override is not None else enabled_tools(cfg)
        if tools:
            body["tools"] = tools
    return urllib.request.Request(
        url, data=json.dumps(body).encode(),
        headers={"Content-Type": "application/json",
                 "Authorization": "Bearer " + cfg.get("api_key", "")})

def chat_api(cfg, messages, use_tools=True, tools_override=None):
    with urllib.request.urlopen(_chat_request(cfg, messages, use_tools, False, tools_override), timeout=120) as r:
        return json.loads(r.read().decode())["choices"][0]["message"]

def chat_api_stream(cfg, messages, on_delta, use_tools=True, tools_override=None,
                    cancel_event=None):
    """SSE 流式：逐字回调 on_delta，工具调用分片拼回完整消息。"""
    content, calls = "", {}
    with urllib.request.urlopen(_chat_request(cfg, messages, use_tools, True, tools_override), timeout=180) as r:
        for raw in r:
            if cancel_event is not None and cancel_event.is_set():
                break
            line = raw.decode("utf-8", "ignore").strip()
            if not line.startswith("data:"):
                continue
            data = line[5:].strip()
            if data == "[DONE]":
                break
            try:
                delta = json.loads(data)["choices"][0].get("delta") or {}
            except Exception:
                continue
            piece = delta.get("content") or ""
            if piece:
                content += piece
                on_delta(content)
            for tc in delta.get("tool_calls") or []:
                slot = calls.setdefault(tc.get("index", 0),
                                        {"id": "", "type": "function",
                                         "function": {"name": "", "arguments": ""}})
                if tc.get("id"):
                    slot["id"] = tc["id"]
                fn = tc.get("function") or {}
                slot["function"]["name"] += fn.get("name") or ""
                slot["function"]["arguments"] += fn.get("arguments") or ""
    msg = {"role": "assistant", "content": content}
    if calls:
        msg["tool_calls"] = [calls[k] for k in sorted(calls)]
    return msg

def normalize_tool_args(name, raw):
    """容错解析模型工具参数：保留字符串内部空格，只清理首尾；
    修正常见字段别名；缺必填参数显式返回给模型补齐，不猜值。"""
    args = raw if isinstance(raw, dict) else None
    if args is None:
        text = str(raw or "").strip()
        try:
            args = json.loads(text or "{}")
        except Exception:
            repaired = re.sub(r",\s*([}\]])", r"\1", text)
            try:
                args = json.loads(repaired)
            except Exception:
                # 单参数工具允许把模型给出的纯文本作为唯一必填值。
                spec = next((x["function"] for x in (TOOLS + MCP_REGISTRY.openai_tools())
                             if x["function"]["name"] == name), {})
                props = spec.get("parameters", {}).get("properties", {})
                required = spec.get("parameters", {}).get("required", [])
                if len(required) == 1 and len(props) == 1 and text:
                    args = {required[0]: text}
                else:
                    return {}, required or list(props), "参数不是有效 JSON"
    if not isinstance(args, dict):
        return {}, [], "参数必须是对象"
    aliases = {
        "q": ("query", "search", "keyword", "关键词", "搜索词"),
        "url": ("link", "网址", "链接", "网页地址"),
        "path": ("file_path", "filepath", "文件路径", "路径", "文件名"),
        "content": ("text", "内容", "正文", "文本"),
        "text": ("content", "内容", "记忆内容"),
    }
    normalized = dict(args)
    for key, names in aliases.items():
        if key not in normalized:
            for alias in names:
                if alias in normalized:
                    normalized[key] = normalized[alias]
                    break
    for key, value in list(normalized.items()):
        # 路径/网址/搜索词去掉外围格式空格；文件正文和记忆文本
        # 必须逐字保留，包括首尾空格与换行，不能统一 strip。
        if key in ("path", "url", "q") and isinstance(value, str):
            normalized[key] = value.strip()
    spec = next((x["function"] for x in (TOOLS + MCP_REGISTRY.openai_tools())
                 if x["function"]["name"] == name), {})
    required = spec.get("parameters", {}).get("required", [])
    missing = [key for key in required
               if key not in normalized or normalized[key] == ""]
    return normalized, missing, ""


def parse_textual_tool_calls(content, allowed_names):
    """Recover strict, explicit JSON tool calls emitted as assistant prose.
    Only registered tool names and object arguments are accepted; arbitrary
    prose is never interpreted as an executable command.
    """
    text = str(content or "")
    allowed = set(allowed_names or ())
    found = []
    decoder = json.JSONDecoder()
    i = 0
    while i < len(text):
        start = text.find("{", i)
        if start < 0:
            break
        try:
            value, end = decoder.raw_decode(text[start:])
        except Exception:
            i = start + 1
            continue
        i = start + max(1, end)
        candidates = []
        if isinstance(value, dict):
            if isinstance(value.get("tool_calls"), list):
                candidates.extend(value["tool_calls"])
            if isinstance(value.get("function_call"), dict):
                candidates.append(value["function_call"])
            if value.get("name") or value.get("function"):
                candidates.append(value)
        for item in candidates:
            if not isinstance(item, dict):
                continue
            fn = item.get("function") if isinstance(item.get("function"), dict) else item
            name = str(fn.get("name") or "").strip()
            args = fn.get("arguments", {})
            if name not in allowed:
                continue
            if isinstance(args, str):
                try:
                    args = json.loads(args or "{}")
                except Exception:
                    continue
            if not isinstance(args, dict):
                continue
            found.append({
                "id": str(item.get("id") or "text-call-" + str(len(found) + 1)),
                "type": "function",
                "function": {"name": name,
                             "arguments": json.dumps(args, ensure_ascii=False)}
            })
    # A repeated JSON object in the same answer must not execute twice.
    unique, seen = [], set()
    for call in found:
        key = (call["function"]["name"], call["function"]["arguments"])
        if key not in seen:
            seen.add(key); unique.append(call)
    return unique[:8]


def run_agent(cfg, history, on_status=lambda s: None, on_delta=lambda s: None,
              confirm_payment=lambda what: False,
              on_decision=lambda dec: None,
              on_confirmation=None,
              cancel_event=None):
    last_user = next((m.get("content", "") for m in reversed(history)
                      if m.get("role") == "user"), "")
    catalog = all_catalog_tools(cfg)
    active_tools = ap2_discovery.pick(last_user, catalog, keep_names=JUST_USED_TOOLS)
    widened_once = False
    msgs = [{"role": "system",
             "content": SYSTEM + "\n" + ap2_decision.decision_prompt_hint() + MEMORY.context()}] + list(history)
    streamed = [False]
    def delta(text):
        streamed[0] = True
        on_delta(ap2_decision.strip_decision_markers_for_stream(text))
    for _ in range(20):
        if cancel_event is not None and cancel_event.is_set():
            return "电脑端任务已停止；未继续后续模型步骤。"
        try:
            m = chat_api_stream(
                cfg, msgs, delta, tools_override=active_tools,
                cancel_event=cancel_event)
        except Exception:
            if cancel_event is not None and cancel_event.is_set():
                return "电脑端任务已停止；未发起备用模型请求。"
            if streamed[0]:
                raise
            try:  # 接口不支持流式或工具：降级整段/纯聊天
                m = chat_api(cfg, msgs, tools_override=active_tools)
            except Exception:
                m = chat_api(cfg, msgs, use_tools=False)
                clean, dec = ap2_decision.extract_decision(m.get("content") or "")
                if dec is not None:
                    on_decision(dec)
                return clean
        if cancel_event is not None and cancel_event.is_set():
            return "电脑端任务已停止；未继续后续模型步骤。"
        calls = m.get("tool_calls") or []
        if not calls:
            # 有些兼容模型把 function call 错发成正文里的 JSON。
            # 仅恢复严格 JSON、已注册工具名和对象参数；不从普通自然语言
            # 猜命令。恢复后进入下面同一套权限/风险/确认/分发流程。
            allowed = {x["function"]["name"] for x in catalog}
            calls = parse_textual_tool_calls(m.get("content") or "", allowed)
            if calls:
                m = dict(m)
                m["tool_calls"] = calls
                m["content"] = ""
            else:
                clean, dec = ap2_decision.extract_decision(m.get("content") or "")
                if dec is not None:
                    on_decision(dec)
                return clean
        msgs.append(m)
        for c in calls:
            if cancel_event is not None and cancel_event.is_set():
                return "电脑端任务已停止；未继续后续工具调用。"
            name = c["function"]["name"]
            on_status(f"正在用工具：{name}")
            args, missing, arg_error = normalize_tool_args(
                name, c["function"].get("arguments") or "{}")
            blob = name + " " + json.dumps(args, ensure_ascii=False)
            is_mcp = MCP_REGISTRY.has_tool(name)
            risk = ap2_discovery.risk_of(name)
            if name not in DISPATCH and not is_mcp:
                if not widened_once:
                    widened_once = True
                    shown = {t["function"]["name"] for t in active_tools}
                    extra = ap2_discovery.widen_once(last_user, catalog, shown, extra_count=24)
                    if extra:
                        active_tools = active_tools + extra
                result = f"没有这个工具：{name}，已从完整目录放宽候选，请换合适工具或直接说明"
            elif arg_error:
                result = "工具参数解析失败：" + arg_error + "；请按工具参数格式重试，或改用其他方式"
            elif missing:
                result = "缺少必填参数：" + "、".join(missing) + "；请从当前请求和对话上下文补齐，不能猜值；无法补齐时向用户追问"
            elif (any(w in blob for w in PAY_WORDS) or risk == ap2_discovery.RISK_CONFIRM) and not confirm_payment(blob[:160]):
                # Phone-linked AP must stop at the exact tool call and return a
                # one-time approval token; do not continue to later tool calls.
                if on_confirmation is not None:
                    on_confirmation({
                        "name": name,
                        "args": json.loads(json.dumps(args, ensure_ascii=False)),
                        "is_mcp": bool(is_mcp),
                        "description": name + " — " + blob[:200],
                    })
                    return "AP2_CONFIRM_REQUIRED"
                result = "高风险或付款类操作需要用户确认，未执行"
            elif TOOL_GROUP.get(name) and not cfg.get("tools", {}).get(TOOL_GROUP[name], True):
                result = "这个工具已在设置里关掉，未调用"
            else:
                try:
                    result = MCP_REGISTRY.call_tool(name, args) if is_mcp else DISPATCH[name](args)
                    if name in JUST_USED_TOOLS:
                        JUST_USED_TOOLS.remove(name)
                    JUST_USED_TOOLS.insert(0, name)
                    del JUST_USED_TOOLS[6:]
                except Exception as e:
                    result = f"工具失败：{e}；请根据失败原因自动换方法，不能整段放弃"
            msgs.append({"role": "tool", "tool_call_id": c.get("id", name),
                         "content": str(result)[:6000]})
    return "步数太多先停下，换个说法再试"

# ---------- 手机连接：局域网配对/同步/遥控接口 ----------
def lan_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]; s.close()
        return ip
    except Exception:
        return "127.0.0.1"

class PhoneLink:
    """兼容配对/遥控接口；全量覆盖记忆的旧 /sync 写入口已停用。"""
    def __init__(self, cfg, get_chats, on_change=lambda: None):
        self.cfg, self.get_chats, self.on_change = cfg, get_chats, on_change
        self.code, self.code_expires, self.server = "", 0, None
        self._fail_count, self._lock_until = 0, 0.0
        self.new_code()
    def new_code(self):
        self.code = f"{secrets.randbelow(900000) + 100000:06d}"
        self.code_expires = time.time() + 300
        return self.code
    def code_text(self):
        return f"{self.code[:3]} {self.code[3:]}"
    def start(self):
        if self.server:
            return True
        link = self
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass
            def _send(self, obj, code=200):
                body = json.dumps(obj, ensure_ascii=False).encode()
                self.send_response(code)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers(); self.wfile.write(body)
            def _body(self):
                try:
                    n = int(self.headers.get("Content-Length") or 0)
                    if n < 0 or n > 2 * 1024 * 1024:
                        return {}
                    return json.loads(self.rfile.read(n).decode("utf-8", "replace") or "{}")
                except Exception:
                    return {}
            def _authed(self):
                token = str(link.cfg.get("phone_token") or "")
                given = str(self.headers.get("Authorization") or "")
                return bool(token) and hmac.compare_digest(given, "Bearer " + token)
            def do_GET(self):
                if self.path == "/status":
                    self._send({"ok": True, "app": "AP电脑端", "version": VERSION,
                                "paired": bool(link.cfg.get("phone_token"))})
                else:
                    self._send({"ok": False}, 404)
            def do_POST(self):
                body = self._body()
                if self.path == "/pair":
                    now = time.time()
                    if now < link._lock_until:
                        return self._send({"ok": False, "error": "失败次数过多，请稍后再试"}, 429)
                    given_code = str(body.get("code", "")).replace(" ", "")
                    if not hmac.compare_digest(given_code, str(link.code)) or now > link.code_expires:
                        link._fail_count += 1
                        if link._fail_count >= 10:
                            link._fail_count = 0
                            link._lock_until = now + 60.0
                        return self._send({"ok": False, "error": "配对码不对或已过期"}, 403)
                    link._fail_count = 0
                    token = secrets.token_urlsafe(24)
                    link.cfg["phone_token"] = token
                    link.cfg["phone_name"] = str(body.get("device") or "手机")[:40]
                    link.cfg["phone_last_sync"] = time.strftime("%Y-%m-%d %H:%M")
                    save_cfg(link.cfg); link.new_code(); link.on_change()
                    return self._send({"ok": True, "token": token, "version": VERSION})
                if not self._authed():
                    return self._send({"ok": False, "error": "未配对"}, 401)
                if self.path == "/execute":
                    if not link.cfg.get("remote_execute"):
                        return self._send({"ok": False, "error": "手机遥控已关"}, 403)
                    kind = str(body.get("kind") or "").strip()
                    text = str(body.get("text") or "").strip()
                    if kind:
                        ok, result = execute(
                            kind, text,
                            bool(body.get("confirmed") or body.get("payment_confirmed")))
                        return self._send({"ok": ok, "result": result},
                                          200 if ok else 400)
                    if not text:
                        return self._send({"ok": False, "error": "没内容"}, 400)
                    if any(w in text for w in PAY_WORDS) and not body.get("payment_confirmed"):
                        return self._send({"ok": False, "need_payment_confirm": True,
                                           "error": "付款类要你在手机上确认"}, 409)
                    try:
                        ans = run_agent(link.cfg, [{"role": "user", "content": text}],
                                        confirm_payment=lambda w: bool(body.get("payment_confirmed")))
                        return self._send({"ok": True, "answer": ans})
                    except Exception as e:
                        return self._send({"ok": False, "error": str(e)}, 500)
                self._send({"ok": False}, 404)
        try:
            self.server = ThreadingHTTPServer(("0.0.0.0", PAIR_PORT), Handler)
        except OSError:
            return False
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        return True
    def disconnect(self):
        self.cfg["phone_token"] = ""; self.cfg["phone_name"] = ""
        self.cfg["phone_last_sync"] = ""
        save_cfg(self.cfg); self.new_code(); self.on_change()

# ---------- 界面（照预览图：浅灰蓝/白卡/靛蓝，Canvas 自绘圆角） ----------
PALETTES = {
    "浅色": dict(bg="#eef0f7", side="#eceef8", card="#ffffff", ink="#23263a",
                sub="#8a8fa8", line="#dde1f0", primary="#5b5bd6", primary_ink="#ffffff",
                soft="#e6e6fb", teal="#2aa7b8", green="#22a35a", red="#d64545",
                bubble_me="#5b5bd6", input="#ffffff"),
    "深色": dict(bg="#171924", side="#1d1f2e", card="#232636", ink="#eceef8",
                sub="#9aa0bd", line="#343850", primary="#6d6de0", primary_ink="#ffffff",
                soft="#2e2f4d", teal="#2aa7b8", green="#35c46f", red="#e06666",
                bubble_me="#5b5bd6", input="#232636"),
}
FONT = "Microsoft YaHei"

def chat_bubble_max_width(viewport_width):
    """聊天气泡随可用内容区收缩，避免小窗口/DPI 缩放时横向溢出。"""
    try:
        width = int(viewport_width)
    except (TypeError, ValueError):
        width = 0
    return max(240, min(560, width - 110))


def _round_rect(cv, x1, y1, x2, y2, r, **kw):
    pts = [x1 + r, y1, x2 - r, y1, x2, y1, x2, y1 + r, x2, y2 - r, x2, y2,
           x2 - r, y2, x1 + r, y2, x1, y2, x1, y2 - r, x1, y1 + r, x1, y1]
    return cv.create_polygon(pts, smooth=True, **kw)


def execute_device_chat(text, request_id=None):
    """手机连接 PC 后的自然语言对话入口；支持任务号取消与一次性确认。"""
    prompt = str(text or "").strip()
    if not prompt:
        return False, "消息是空的，没有发送"
    cfg = load_cfg()
    if not cfg.get("api_key"):
        return False, "电脑端尚未配置模型密钥，请先在 AP 设置里完成模型配置"
    task_id = str(request_id or secrets.token_urlsafe(12))
    cancel_event = threading.Event()
    with _DEVICE_CHAT_CANCEL_LOCK:
        now = time.time()
        for old_id, at in list(_DEVICE_CHAT_CANCELLED.items()):
            if now - at > 600:
                _DEVICE_CHAT_CANCELLED.pop(old_id, None)
        if task_id in _DEVICE_CHAT_CANCELLED:
            _DEVICE_CHAT_CANCELLED.pop(task_id, None)
            return False, "电脑端任务已收到停止请求，未开始执行"
        _DEVICE_CHAT_ACTIVE[task_id] = cancel_event
    try:
        with _DEVICE_CHAT_LOCK:
            history = load_json(DEVICE_CHATS, [])
            if not isinstance(history, list):
                history = []
            history = [m for m in history[-38:]
                       if isinstance(m, dict) and
                       m.get("role") in ("user", "assistant") and
                       isinstance(m.get("content"), str)]
            history.append({"role": "user", "content": prompt})
            pending_action = [None]
            try:
                answer = run_agent(
                    cfg, history,
                    # Intentionally never auto-approve from a phone session.
                    # run_agent routes this false result to on_confirmation;
                    # we return the exact pending tool call as a one-time token,
                    # then the phone's explicit approval consumes that token.
                    confirm_payment=lambda _what: False,
                    on_decision=lambda item: None,
                    on_confirmation=lambda item: pending_action.__setitem__(0, item),
                    cancel_event=cancel_event)
            except Exception as exc:
                return False, "电脑端 AP 对话失败：" + str(exc)[:500]
            if cancel_event.is_set():
                history.append({"role": "assistant",
                                "content": "电脑端任务已停止；当前正在执行的单个外部工具可能无法强制中断。"})
                save_json(DEVICE_CHATS, history[-40:])
                return False, "已停止后续模型步骤；如果某个外部工具已开始运行，它可能要等自身返回才结束。"
            if pending_action[0] is not None:
                token = secrets.token_urlsafe(18)
                _DEVICE_CHAT_PENDING[token] = {
                    **pending_action[0],
                    "expires_at": time.time() + 180,
                }
                what = pending_action[0].get("description", "一项高风险操作")
                history.append({"role": "assistant",
                                "content": "这项操作需要你在手机上确认；尚未执行。"})
                save_json(DEVICE_CHATS, history[-40:])
                return True, _DEVICE_CHAT_CONFIRM_PREFIX + json.dumps(
                    {"id": token, "what": what}, ensure_ascii=False)
            answer = str(answer or "").strip()
            if not answer:
                answer = "电脑端 AP 已处理，但没有返回文字内容。"
            history.append({"role": "assistant", "content": answer})
            save_json(DEVICE_CHATS, history[-40:])
            return True, answer
    finally:
        with _DEVICE_CHAT_CANCEL_LOCK:
            _DEVICE_CHAT_ACTIVE.pop(task_id, None)
            _DEVICE_CHAT_FINISHED[task_id] = time.time()
            for old_id, at in list(_DEVICE_CHAT_FINISHED.items()):
                if time.time() - at > 600:
                    _DEVICE_CHAT_FINISHED.pop(old_id, None)


def cancel_device_chat(request_id):
    """Request cancellation of one PC chat task; no other task is affected."""
    task_id = str(request_id or "").strip()
    if not task_id:
        return False, "缺少任务编号，无法停止"
    with _DEVICE_CHAT_CANCEL_LOCK:
        now = time.time()
        for old_id, at in list(_DEVICE_CHAT_FINISHED.items()):
            if now - at > 600:
                _DEVICE_CHAT_FINISHED.pop(old_id, None)
        if task_id in _DEVICE_CHAT_FINISHED:
            return False, "电脑端这条对话任务已经结束，停止请求没有改变已完成结果"
        event = _DEVICE_CHAT_ACTIVE.get(task_id)
        if event is not None:
            event.set()
            return True, "已向电脑这条对话任务发出停止信号；正在运行的单个外部工具可能无法强制中断"
        _DEVICE_CHAT_CANCELLED[task_id] = now
        if len(_DEVICE_CHAT_CANCELLED) > 200:
            oldest = min(_DEVICE_CHAT_CANCELLED, key=_DEVICE_CHAT_CANCELLED.get)
            _DEVICE_CHAT_CANCELLED.pop(oldest, None)
        return True, "停止请求已登记；若任务尚未开始，电脑将跳过它"


def confirm_device_chat(token):
    """Consume one approval token and execute only the exact pending tool call."""
    key = str(token or "").strip()
    with _DEVICE_CHAT_LOCK:
        pending = _DEVICE_CHAT_PENDING.pop(key, None)
        if not pending:
            return False, "确认已失效或已经使用；电脑没有执行，请重新发起操作"
        if time.time() > float(pending.get("expires_at") or 0):
            return False, "确认已过期；电脑没有执行，请重新发起操作"
        name = str(pending.get("name") or "")
        args = pending.get("args") if isinstance(pending.get("args"), dict) else {}
        is_mcp = bool(pending.get("is_mcp"))
        try:
            if TOOL_GROUP.get(name) and not load_cfg().get("tools", {}).get(
                    TOOL_GROUP[name], True):
                return False, "该工具已在电脑端设置中关闭，未执行"
            if is_mcp:
                if not MCP_REGISTRY.has_tool(name):
                    return False, "原 MCP 工具已不可用，未执行"
                result = MCP_REGISTRY.call_tool(name, args)
            else:
                handler = DISPATCH.get(name)
                if handler is None:
                    return False, "原操作工具已不可用，未执行"
                result = handler(args)
            result_text = str(result or "操作已执行")
            history = load_json(DEVICE_CHATS, [])
            if not isinstance(history, list):
                history = []
            history.append({"role": "assistant",
                            "content": "已确认并执行「%s」：%s" %
                                       (name, result_text[:3000])})
            save_json(DEVICE_CHATS, history[-40:])
            return True, "已确认并执行「%s」：%s" % (name, result_text[:3000])
        except Exception as exc:
            return False, "确认后执行失败：%s" % str(exc)[:400]

def gui_main():
    import tkinter as tk
    from tkinter import font as tkfont, messagebox
    cfg = load_cfg()
    chats = load_json(CHATS, [{"title": "新对话", "msgs": [], "time": ""}])
    if not chats:
        chats = [{"title": "新对话", "msgs": [], "time": ""}]
    cur, busy = [0], [False]
    P = [PALETTES.get(cfg.get("theme"), PALETTES["浅色"])]
    FS = [12 if cfg.get("font_size") == "大" else 11]

    root = tk.Tk()
    # Windows 桌面端的 Entry/Text 默认没有统一的右键编辑菜单。
    # 给所有输入控件补齐剪切/复制/粘贴/全选，不改变原有键盘快捷键。
    def _select_all_text(widget):
        try:
            if widget.winfo_class() == "Text":
                widget.tag_add("sel", "1.0", "end-1c")
                widget.mark_set("insert", "end-1c")
            else:
                widget.selection_range(0, tk.END)
                widget.icursor(tk.END)
            widget.focus_set()
        except tk.TclError:
            pass

    def _show_text_context_menu(event):
        widget = event.widget
        menu = tk.Menu(widget, tearoff=0)
        try:
            has_selection = bool(widget.selection_get())
        except tk.TclError:
            has_selection = False
        try:
            editable = str(widget.cget("state")) not in ("disabled", "readonly")
        except (tk.TclError, TypeError):
            editable = True
        menu.add_command(label="剪切", accelerator="Ctrl+X",
                         state="normal" if has_selection and editable else "disabled",
                         command=lambda w=widget: w.event_generate("<<Cut>>"))
        menu.add_command(label="复制", accelerator="Ctrl+C",
                         state="normal" if has_selection else "disabled",
                         command=lambda w=widget: w.event_generate("<<Copy>>"))
        menu.add_command(label="粘贴", accelerator="Ctrl+V",
                         state="normal" if editable else "disabled",
                         command=lambda w=widget: w.event_generate("<<Paste>>"))
        menu.add_separator()
        menu.add_command(label="全选", accelerator="Ctrl+A",
                         command=lambda w=widget: _select_all_text(w))
        try:
            menu.tk_popup(event.x_root, event.y_root)
        finally:
            menu.grab_release()
        return "break"

    for _class_name in ("Entry", "Text", "TEntry", "TCombobox", "Spinbox"):
        root.bind_class(_class_name, "<Button-3>", _show_text_context_menu, add="+")
        root.bind_class(_class_name, "<Button-2>", _show_text_context_menu, add="+")
    root.title(f"AP 电脑端 v{VERSION}")
    root.geometry("1100x720"); root.minsize(760, 520)
    root.configure(bg=P[0]["bg"])

    update_running = [False]

    def check_pc_update():
        # Tray and settings entry points share this guard: never stage two
        # downloads or launch two replacement processes concurrently.
        if update_running[0]:
            return
        update_running[0] = True

        def finish_error(title, message):
            update_running[0] = False
            messagebox.showerror(title, message)

        def worker():
            try:
                current_exe = Path(sys.executable if getattr(sys, "frozen", False) else __file__).resolve()
                if not getattr(sys, "frozen", False):
                    raise RuntimeError("开发运行模式不支持自替换，请使用打包版检查更新")
                staged, manifest = ap2_updater.stage_update(VERSION, current_exe)
                if staged is None:
                    root.after(0, lambda: (
                        update_running.__setitem__(0, False),
                        messagebox.showinfo("AP 更新", f"当前已是最新版本 v{VERSION}")
                    ))
                    return
                exe, new_file, temp_dir = staged

                def confirm():
                    if not messagebox.askyesno("发现更新", f"发现版本 v{manifest['version']}。\\n已完成下载与 SHA-256 校验，是否立即重启安装？"):
                        shutil.rmtree(temp_dir, ignore_errors=True)
                        update_running[0] = False
                        return
                    try:
                        ap2_updater.launch_replacement(exe, new_file, temp_dir, os.getpid())
                        root.destroy()
                    except Exception as exc:
                        shutil.rmtree(temp_dir, ignore_errors=True)
                        finish_error("更新失败", f"原版本保持不变。\\n{exc}")

                root.after(0, confirm)
            except Exception as exc:
                root.after(0, lambda error=exc: finish_error("检查更新失败", str(error)))

        threading.Thread(target=worker, daemon=True, name="ap-pc-update-check").start()


    # 三种窗口状态：任务栏最小化、系统托盘、桌面边缘迷你悬浮图标。
    # 所有隐藏状态均保留当前进程与手机遥控后台服务。
    tray = {"icon": None}
    mini = {"window": None, "drag": None, "moved": False}
    fully_hidden = [False]
    global_hotkey = [None]

    def _tray_image():
        from PIL import Image, ImageDraw
        im = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
        d = ImageDraw.Draw(im)
        d.ellipse((2, 2, 62, 62), fill=(91, 91, 214, 255))
        d.text((14, 22), "AP", fill=(255, 255, 255, 255))
        return im

    def _close_mini():
        win = mini["window"]
        mini["window"] = None
        if win is not None:
            try:
                win.destroy()
            except Exception:
                pass

    def _restore_window():
        fully_hidden[0] = False
        _close_mini()
        root.deiconify()
        root.state("normal")
        root.lift()
        try:
            root.focus_force()
        except Exception:
            pass

    def _tray_show(icon=None, item=None):
        root.after(0, _restore_window)

    def _tray_minimize(icon=None, item=None):
        def _minimize():
            _close_mini()
            root.deiconify()
            root.iconify()
        root.after(0, _minimize)

    def _tray_mini(icon=None, item=None):
        root.after(0, show_mini)

    def _tray_exit(icon=None, item=None):
        def _quit():
            _close_mini()
            if global_hotkey[0] is not None:
                global_hotkey[0].stop()
            _stop_tray_icon()
            root.destroy()
        root.after(0, _quit)

    def _stop_tray_icon():
        """Remove the shell notification icon synchronously before losing its handle."""
        icon = tray.get("icon")
        tray["icon"] = None
        if icon is None:
            return
        # pystray's visible setter issues NIM_DELETE on Windows; stop then
        # joins its detached message-loop thread to avoid a stale tray icon.
        try:
            icon.visible = False
        except Exception:
            pass
        try:
            icon.stop()
        except Exception:
            pass
        worker = getattr(icon, "_thread", None)
        if worker is not None and worker is not threading.current_thread():
            try:
                worker.join(timeout=2.0)
            except Exception:
                pass

    def _ensure_tray():
        if tray["icon"] is not None:
            return True
        try:
            import pystray
            menu = pystray.Menu(
                pystray.MenuItem("打开 AP电脑端", _tray_show, default=True),
                pystray.MenuItem("检查更新", lambda icon, item: root.after(0, check_pc_update)),
                pystray.MenuItem("最小化到任务栏", _tray_minimize),
                pystray.MenuItem("显示迷你悬浮图标", _tray_mini),
                pystray.MenuItem("彻底隐藏（Ctrl+Alt+Shift+A）", lambda icon, item: root.after(0, hide_completely)),
                pystray.MenuItem("隐藏到系统托盘", lambda icon, item: root.after(0, hide_to_tray)),
                pystray.MenuItem("退出 AP电脑端", _tray_exit))
            tray["icon"] = pystray.Icon(
                "AP电脑端", _tray_image(), "AP电脑端", menu)
            tray["icon"].run_detached()
            return True
        except Exception as exc:
            tray["icon"] = None
            messagebox.showerror("托盘启动失败",
                                 f"托盘组件启动失败，窗口保持打开。\\n{exc}")
            return False

    def hide_to_tray():
        fully_hidden[0] = False
        if not _ensure_tray():
            return
        _close_mini()
        root.withdraw()

    def hide_completely():
        # No taskbar window, tray icon, or floating AP badge remains.
        # The registered OS hotkey is the sole way back while hidden.
        if global_hotkey[0] is None or not global_hotkey[0].registered:
            messagebox.showwarning(
                "无法彻底隐藏",
                "全局快捷键未成功注册。请先释放 Ctrl+Alt+Shift+A，避免 AP 隐藏后无法找回。")
            return
        fully_hidden[0] = True
        _close_mini()
        _stop_tray_icon()
        root.withdraw()
        try:
            root.update_idletasks()
        except Exception:
            pass

    def toggle_hidden_mode():
        if fully_hidden[0]:
            _restore_window()
        else:
            hide_completely()

    def _global_hotkey_callback():
        try:
            root.after(0, toggle_hidden_mode)
        except Exception:
            pass

    def show_mini():
        _close_mini()
        root.withdraw()
        win = tk.Toplevel(root)
        mini["window"] = win
        win.overrideredirect(True)
        win.attributes("-topmost", True)
        try:
            win.attributes("-alpha", 0.94)
        except Exception:
            pass
        size = 62
        screen_w, screen_h = win.winfo_screenwidth(), win.winfo_screenheight()
        x, y = max(0, screen_w - size - 12), max(80, screen_h // 2 - size // 2)
        win.geometry(f"{size}x{size}+{x}+{y}")
        cv = tk.Canvas(win, width=size, height=size, bg="#202020",
                       highlightthickness=0, bd=0)
        cv.pack(fill="both", expand=True)
        cv.create_oval(3, 3, size-3, size-3, fill="#5b5bd6",
                       outline="#ffffff", width=2)
        cv.create_text(size//2, size//2, text="AP",
                       fill="white", font=("Segoe UI", 14, "bold"))

        def _press(event):
            mini["drag"] = (event.x_root, event.y_root,
                            win.winfo_x(), win.winfo_y())
            mini["moved"] = False

        def _drag(event):
            if not mini["drag"]:
                return
            sx, sy, ox, oy = mini["drag"]
            dx, dy = event.x_root - sx, event.y_root - sy
            if abs(dx) + abs(dy) > 4:
                mini["moved"] = True
            nx = min(max(0, ox + dx), screen_w - size)
            ny = min(max(0, oy + dy), screen_h - size)
            win.geometry(f"+{nx}+{ny}")

        def _release(event):
            if not mini["drag"]:
                return
            if not mini["moved"]:
                _restore_window()
            else:
                # 松手后吸附到最近的左右屏幕边缘。
                nx = win.winfo_x()
                edge_x = 0 if nx + size // 2 < screen_w // 2 else screen_w - size
                ny = min(max(0, win.winfo_y()), screen_h - size)
                win.geometry(f"+{edge_x}+{ny}")
            mini["drag"] = None

        def _context(event):
            menu = tk.Menu(win, tearoff=0)
            menu.add_command(label="打开 AP电脑端", command=_restore_window)
            menu.add_command(label="彻底隐藏（Ctrl+Alt+Shift+A）", command=hide_completely)
            menu.add_command(label="隐藏到系统托盘", command=hide_to_tray)
            menu.add_command(label="退出 AP电脑端", command=_tray_exit)
            menu.tk_popup(event.x_root, event.y_root)

        for widget in (win, cv):
            widget.bind("<ButtonPress-1>", _press)
            widget.bind("<B1-Motion>", _drag)
            widget.bind("<ButtonRelease-1>", _release)
            widget.bind("<Button-3>", _context)

    root.protocol("WM_DELETE_WINDOW", hide_to_tray)
    root.bind_all("<Control-Shift-m>", lambda event: show_mini())
    root.bind_all("<Control-Alt-Shift-a>", lambda event: toggle_hidden_mode())
    def _cleanup_hotkey(event):
        if event.widget is root and global_hotkey[0] is not None:
            global_hotkey[0].stop()
    root.bind("<Destroy>", _cleanup_hotkey, add="+")

    def F(size, bold=False):
        return (FONT, size, "bold") if bold else (FONT, size)

    class RButton(tk.Canvas):
        """圆角按钮：Canvas 自绘，支持禁用态。"""
        def __init__(self, parent, text, command, bg=None, fg=None, size=11,
                     bold=True, width=None, height=38, outline=None):
            self.text, self.command, self.enabled = text, command, True
            self.bg_c = bg or P[0]["primary"]; self.fg_c = fg or P[0]["primary_ink"]
            self.outline, self.size, self.height = outline, size, height
            w = width or (tkfont.Font(family=FONT, size=size).measure(text) + 36)
            super().__init__(parent, width=w, height=height, bg=parent.cget("bg"),
                             highlightthickness=0, cursor="hand2")
            self.width = w
            self.bind("<Button-1>", self._click)
            self.draw()
        def draw(self):
            self.delete("all")
            fill = self.bg_c if self.enabled else P[0]["line"]
            _round_rect(self, 1, 1, self.width - 1, self.height - 1, 11,
                        fill=fill, outline=self.outline or fill, width=1)
            self.create_text(self.width / 2, self.height / 2, text=self.text,
                             fill=self.fg_c if self.enabled else P[0]["sub"],
                             font=F(self.size, True))
        def _click(self, _=None):
            if self.enabled and self.command:
                self.command()
        def set_enabled(self, on):
            self.enabled = on
            self.configure(cursor="hand2" if on else "arrow")
            self.draw()

    def card(parent, pady=6):
        outer = tk.Frame(parent, bg=P[0]["bg"])
        outer.pack(fill="x", pady=pady)
        inner = tk.Frame(outer, bg=P[0]["card"], highlightbackground=P[0]["line"],
                         highlightthickness=1)
        inner.pack(fill="x")
        return inner

    def row(parent, title, sub="", right=None, title_color=None, command=None):
        f = tk.Frame(parent, bg=P[0]["card"], cursor="hand2" if command else "arrow")
        f.pack(fill="x", padx=18, pady=9)
        left = tk.Frame(f, bg=P[0]["card"]); left.pack(side="left", fill="x", expand=True)
        tk.Label(left, text=title, font=F(12), fg=title_color or P[0]["ink"],
                 bg=P[0]["card"], anchor="w").pack(anchor="w")
        if sub:
            tk.Label(left, text=sub, font=F(10), fg=P[0]["sub"],
                     bg=P[0]["card"], anchor="w").pack(anchor="w")
        if right is not None:
            right(f)
        if command:
            for w in (f, left) + tuple(left.winfo_children()):
                w.bind("<Button-1>", lambda e: command())
        return f

    def divider(parent):
        tk.Frame(parent, bg=P[0]["line"], height=1).pack(fill="x", padx=18)

    def switch(parent, get, set_):
        cv = tk.Canvas(parent, width=52, height=30, bg=P[0]["card"],
                       highlightthickness=0, cursor="hand2")
        def draw():
            cv.delete("all")
            on = get()
            _round_rect(cv, 1, 2, 51, 28, 13, fill=P[0]["primary"] if on else "#c9cede",
                        outline="")
            cx = 38 if on else 15
            cv.create_oval(cx - 11, 4, cx + 11, 26, fill="white", outline="")
        cv.bind("<Button-1>", lambda e: (set_(not get()), draw()))
        draw(); cv.pack(side="right")
        return cv

    def scroll_area(parent, bg):
        wrap = tk.Frame(parent, bg=bg); wrap.pack(fill="both", expand=True)
        cv = tk.Canvas(wrap, bg=bg, highlightthickness=0)
        bar = tk.Scrollbar(wrap, orient="vertical", command=cv.yview)
        cv.configure(yscrollcommand=bar.set)
        bar.pack(side="right", fill="y"); cv.pack(side="left", fill="both", expand=True)
        inner = tk.Frame(cv, bg=bg)
        win = cv.create_window((0, 0), window=inner, anchor="nw")
        inner.bind("<Configure>", lambda e: cv.configure(scrollregion=cv.bbox("all")))
        cv.bind("<Configure>", lambda e: cv.itemconfigure(win, width=e.width))
        def wheel(e):
            cv.yview_scroll(int(-e.delta / 120) or (1 if e.delta < 0 else -1), "units")
        cv.bind("<MouseWheel>", wheel); inner.bind("<MouseWheel>", wheel)
        return cv, inner

    # ----- 骨架：侧栏 + 三个页面 -----
    side = tk.Frame(root, width=252, bg=P[0]["side"])
    side.pack(side="left", fill="y"); side.pack_propagate(False)
    main_f = tk.Frame(root, bg=P[0]["bg"]); main_f.pack(side="right", fill="both", expand=True)
    views = {}
    for name in ("chat", "settings", "connect"):
        v = tk.Frame(main_f, bg=P[0]["bg"])
        v.place(relx=0, rely=0, relwidth=1, relheight=1)
        views[name] = v
    def show_view(name):
        views[name].tkraise()
        if name == "connect":
            refresh_connect()
        if name == "settings":
            refresh_settings()
    # 手机只使用主遥控服务的 16 位配对码；不再启动旧 6 位 /pair 服务。
    start_remote_background()

    # ----- 侧栏 -----
    head = tk.Frame(side, bg=P[0]["side"]); head.pack(fill="x", padx=18, pady=(18, 8))
    tk.Label(head, text="AP", font=F(22, True), fg=P[0]["primary"],
             bg=P[0]["side"]).pack(side="left")
    tk.Label(head, text=" 电脑端", font=F(14, True), fg=P[0]["ink"],
             bg=P[0]["side"]).pack(side="left", pady=(6, 0))
    def new_chat():
        chats.insert(0, {"title": "新对话", "msgs": [], "time": "刚刚"})
        cur[0] = 0; save_json(CHATS, chats); refresh_list(); render_chat(); show_view("chat")
    RButton(side, "＋  新对话", new_chat, width=216, height=42).pack(padx=18, pady=8)
    tk.Label(side, text="最近对话", font=F(10, True), fg=P[0]["sub"],
             bg=P[0]["side"], anchor="w").pack(fill="x", padx=20, pady=(8, 4))
    list_cv, list_inner = scroll_area(side, P[0]["side"])
    def refresh_list():
        for w in list_inner.winfo_children():
            w.destroy()
        for i, c in enumerate(chats):
            sel = i == cur[0]
            bg = P[0]["card"] if sel else P[0]["side"]
            item = tk.Frame(list_inner, bg=bg, cursor="hand2",
                            highlightbackground=P[0]["line"] if sel else bg,
                            highlightthickness=1)
            item.pack(fill="x", padx=14, pady=3)
            txt = tk.Frame(item, bg=bg); txt.pack(side="left", fill="x", expand=True, padx=10, pady=7)
            tk.Label(txt, text=c.get("title", "新对话")[:20], font=F(11, sel),
                     fg=P[0]["ink"], bg=bg, anchor="w").pack(anchor="w")
            tk.Label(txt, text=c.get("time", ""), font=F(9), fg=P[0]["sub"],
                     bg=bg, anchor="w").pack(anchor="w")
            def pick(i=i):
                cur[0] = i; refresh_list(); render_chat(); show_view("chat")
            def delete(i=i):
                if busy[0]:
                    return
                chats.pop(i)
                if not chats:
                    chats.append({"title": "新对话", "msgs": [], "time": ""})
                cur[0] = max(0, min(cur[0], len(chats) - 1))
                save_json(CHATS, chats); refresh_list(); render_chat()
            dele = tk.Label(item, text="×", font=F(14), fg=P[0]["sub"], bg=bg, cursor="hand2")
            dele.pack(side="right", padx=8)
            dele.bind("<Button-1>", lambda e, d=delete: d())
            for w in (item, txt) + tuple(txt.winfo_children()):
                w.bind("<Button-1>", lambda e, p=pick: p())
    tk.Frame(side, bg=P[0]["line"], height=1).pack(fill="x", padx=18, pady=8)
    for label, view in (("长期记忆", "settings"), ("手机连接", "connect"), ("设置", "settings")):
        lb = tk.Label(side, text=label, font=F(12), fg=P[0]["ink"], bg=P[0]["side"],
                      anchor="w", cursor="hand2")
        lb.pack(fill="x", padx=20, pady=7)
        lb.bind("<Button-1>", lambda e, v=view: show_view(v))

    # ----- 聊天页 -----
    chat_v = views["chat"]
    top = tk.Frame(chat_v, bg=P[0]["bg"]); top.pack(fill="x", padx=22, pady=(16, 8))
    model_btn = RButton(top, "", lambda: show_view("settings"), bg=P[0]["soft"],
                        fg=P[0]["primary"], size=11, width=230, height=34)
    model_btn.pack(side="left")
    RButton(top, "彻底隐藏", hide_completely, bg=P[0]["soft"],
            fg=P[0]["primary"], size=10, width=92, height=34).pack(side="right")
    def refresh_model_btn():
        model_btn.text = f"{cfg.get('model') or '未选模型'}  切换"
        model_btn.draw()
    status = tk.StringVar(value="")
    tk.Label(top, textvariable=status, font=F(10), fg=P[0]["sub"],
             bg=P[0]["bg"]).pack(side="left", padx=12)
    tk.Label(top, text="联网搜索 · 文件 · 记忆", font=F(10), fg=P[0]["sub"],
             bg=P[0]["bg"]).pack(side="right")
    tk.Frame(chat_v, bg=P[0]["line"], height=1).pack(fill="x", padx=22)
    chat_cv, chat_inner = scroll_area(chat_v, P[0]["bg"])
    stream_label = [None]

    def bubble(role, content):
        mine = role == "user"
        wrap = tk.Frame(chat_inner, bg=P[0]["bg"])
        wrap.pack(fill="x", padx=22, pady=7)
        if not mine:
            av = tk.Canvas(wrap, width=38, height=38, bg=P[0]["bg"], highlightthickness=0)
            av.create_oval(1, 1, 37, 37, fill=P[0]["teal"], outline="")
            av.create_text(19, 19, text="AP", fill="white", font=F(11, True))
            av.pack(side="left", anchor="n", padx=(0, 10))
        cv = tk.Canvas(wrap, bg=P[0]["bg"], highlightthickness=0)
        cv.pack(side="right" if mine else "left", anchor="n")
        font = tkfont.Font(family=FONT, size=FS[0])
        max_w = chat_bubble_max_width(chat_cv.winfo_width())
        lines = []
        for para in (content or "").split("\n"):
            line = ""
            for ch in para:
                if font.measure(line + ch) > max_w - 36 and line:
                    lines.append(line); line = ch
                else:
                    line += ch
            lines.append(line)
        w = min(max_w, max([font.measure(x) for x in lines] + [40]) + 36)
        h = len(lines) * (FS[0] + 9) + 26
        cv.configure(width=w, height=h)
        _round_rect(cv, 1, 1, w - 1, h - 1, 14,
                    fill=P[0]["bubble_me"] if mine else P[0]["card"],
                    outline=P[0]["line"] if not mine else P[0]["bubble_me"])
        cv.create_text(18, 13, text="\n".join(lines), anchor="nw", font=font,
                       fill="white" if mine else P[0]["ink"],
                       width=w - 36)
        return cv

    def render_chat(keep_position=False):
        previous_y = chat_cv.yview()[0] if keep_position else 1.0
        for w in chat_inner.winfo_children():
            w.destroy()
        stream_label[0] = None
        msgs = chats[cur[0]].get("msgs", [])
        if not msgs:
            tk.Label(chat_inner, text="跟 AP 说点什么…", font=F(12), fg=P[0]["sub"],
                     bg=P[0]["bg"]).pack(pady=40)
        for m in msgs:
            bubble(m["role"], m["content"])
        root.after(50, lambda: chat_cv.yview_moveto(previous_y))

    chat_resize_job = [None]
    def _schedule_chat_resize(_event=None):
        if busy[0]:
            return
        if chat_resize_job[0] is not None:
            try:
                root.after_cancel(chat_resize_job[0])
            except Exception:
                pass
        chat_resize_job[0] = root.after(
            120, lambda: (chat_resize_job.__setitem__(0, None),
                          render_chat(keep_position=True)))
    chat_cv.bind("<Configure>", _schedule_chat_resize, add="+")

    bottom = tk.Frame(chat_v, bg=P[0]["bg"]); bottom.pack(fill="x", padx=22, pady=14)
    bar = tk.Frame(bottom, bg=P[0]["input"], highlightbackground=P[0]["line"],
                   highlightthickness=1)
    bar.pack(fill="x")
    tk.Label(bar, text="＋", font=F(16), fg=P[0]["sub"], bg=P[0]["input"]).pack(side="left", padx=14)
    entry = tk.Entry(bar, font=F(12), bg=P[0]["input"], fg=P[0]["ink"],
                     relief="flat", insertbackground=P[0]["ink"])
    entry.pack(side="left", fill="x", expand=True, ipady=13)
    entry.insert(0, "跟 AP 说点什么…"); entry.configure(fg=P[0]["sub"])
    def entry_focus(_=None):
        if entry.get() == "跟 AP 说点什么…":
            entry.delete(0, "end"); entry.configure(fg=P[0]["ink"])
    def entry_blur(_=None):
        if not entry.get():
            entry.insert(0, "跟 AP 说点什么…"); entry.configure(fg=P[0]["sub"])
    entry.bind("<FocusIn>", entry_focus); entry.bind("<FocusOut>", entry_blur)

    def confirm_payment_ui(what):
        done, answer = threading.Event(), [False]
        def ask():
            answer[0] = messagebox.askyesno("付款确认", f"这一步碰到付款类操作：\n{what}\n\n确认执行？")
            done.set()
        root.after(0, ask); done.wait(120)
        return answer[0]

    def send(_=None):
        if busy[0]:
            return
        q = entry.get().strip()
        if not q or q == "跟 AP 说点什么…":
            return
        if not cfg.get("api_key"):
            messagebox.showwarning("AP", "先在设置里填密钥"); show_view("settings"); return
        entry.delete(0, "end")
        chat = chats[cur[0]]
        chat["msgs"].append({"role": "user", "content": q})
        chat["time"] = "刚刚"
        if chat.get("title") in ("", "新对话"):
            chat["title"] = q[:18]
        save_json(CHATS, chats); refresh_list(); render_chat()
        busy[0] = True; send_btn.set_enabled(False); status.set("思考中…")
        live = [None]
        def on_delta(text):
            def upd():
                if live[0] is None:
                    live[0] = bubble("assistant", text)
                else:
                    # 流式逐字：重绘最后一只气泡
                    parent = live[0].master
                    live[0].destroy()
                    # 在原位置重建：简单做法是追加新气泡并删旧容器
                    parent.destroy()
                    live[0] = bubble("assistant", text)
                chat_cv.yview_moveto(1.0)
            root.after(0, upd)
        pending_decision = [None]
        def render_decision_card(dec):
            if dec is None:
                return
            box = tk.Frame(chat_inner, bg=P[0]["card"],
                           highlightbackground=P[0]["line"], highlightthickness=1)
            box.pack(fill="x", padx=28, pady=(4, 10))
            decision_width = max(300, chat_cv.winfo_width() - 90)
            tk.Label(box, text=dec.title, font=F(11, True), fg=P[0]["ink"],
                     bg=P[0]["card"], wraplength=decision_width, justify="left").pack(
                         anchor="w", padx=14, pady=(10, 6))
            for opt in dec.options:
                btn_row = tk.Frame(box, bg=P[0]["card"])
                btn_row.pack(fill="x", padx=14, pady=3)
                def _choose(reply_text=opt.reply):
                    if busy[0]:
                        return
                    entry.delete(0, "end")
                    entry.insert(0, reply_text)
                    send()
                RButton(btn_row, opt.label, _choose, bg=P[0]["soft"],
                        fg=P[0]["primary"], width=180, height=32).pack(side="left")
                tk.Label(btn_row, text=opt.effect, font=F(9), fg=P[0]["sub"],
                         bg=P[0]["card"], wraplength=max(220, decision_width - 210), justify="left").pack(
                             side="left", padx=10)
            tk.Frame(box, bg=P[0]["card"], height=8).pack()
            chat_cv.yview_moveto(1.0)
        def work():
            try:
                ans = run_agent(cfg, chat["msgs"],
                                lambda s: root.after(0, status.set, s),
                                on_delta, confirm_payment_ui,
                                on_decision=lambda d: pending_decision.__setitem__(0, d))
            except Exception as e:
                ans = f"没办成：{e}"
            chat["msgs"].append({"role": "assistant", "content": ans})
            save_json(CHATS, chats)
            def finish():
                busy[0] = False; send_btn.set_enabled(True); status.set("")
                render_chat(); refresh_list()
                if pending_decision[0] is not None:
                    render_decision_card(pending_decision[0])
            root.after(0, finish)
        threading.Thread(target=work, daemon=True).start()
    entry.bind("<Return>", send)
    send_btn = RButton(bar, "发送", send, width=84, height=40)
    send_btn.pack(side="right", padx=8, pady=6)

    # ----- 设置页（左分类右卡片） -----
    set_v = views["settings"]
    set_head = tk.Frame(set_v, bg=P[0]["bg"]); set_head.pack(fill="x", padx=22, pady=(16, 6))
    RButton(set_head, "‹ 返回", lambda: show_view("chat"), bg=P[0]["soft"],
            fg=P[0]["primary"], width=84, height=34).pack(side="left")
    tk.Label(set_head, text="设置", font=F(16, True), fg=P[0]["ink"],
             bg=P[0]["bg"]).pack(side="left", padx=14)
    set_body = tk.Frame(set_v, bg=P[0]["bg"]); set_body.pack(fill="both", expand=True)
    set_cats = tk.Frame(set_body, width=210, bg=P[0]["side"])
    set_cats.pack(side="left", fill="y"); set_cats.pack_propagate(False)
    set_cv, set_inner = scroll_area(set_body, P[0]["bg"])
    CATS = [("模型", "当前模型与密钥"), ("记忆", "长期记忆"),
            ("工具", "联网 · 文件 · 状态"), ("Clash", "内置代理 · 订阅"),
            ("后台", "隐藏模式 · 快捷键"), ("外观", "主题与字号"),
            ("关于", "版本与更新")]
    cur_cat = ["模型"]
    def refresh_settings():
        for w in set_cats.winfo_children():
            w.destroy()
        tk.Label(set_cats, text="AP 设置", font=F(15, True), fg=P[0]["primary"],
                 bg=P[0]["side"], anchor="w").pack(fill="x", padx=18, pady=14)
        for name, sub in CATS:
            sel = name == cur_cat[0]
            bg = P[0]["card"] if sel else P[0]["side"]
            item = tk.Frame(set_cats, bg=bg, cursor="hand2",
                            highlightbackground=P[0]["line"] if sel else bg,
                            highlightthickness=1)
            item.pack(fill="x", padx=12, pady=4)
            dot = tk.Canvas(item, width=26, height=26, bg=bg, highlightthickness=0)
            dot.create_oval(2, 2, 24, 24, fill=P[0]["primary"] if sel else "#c9cede", outline="")
            dot.pack(side="left", padx=(10, 8), pady=10)
            txt = tk.Frame(item, bg=bg); txt.pack(side="left", pady=8)
            tk.Label(txt, text=name, font=F(12, sel), fg=P[0]["ink"], bg=bg,
                     anchor="w").pack(anchor="w")
            tk.Label(txt, text=sub, font=F(9), fg=P[0]["sub"], bg=bg,
                     anchor="w").pack(anchor="w")
            def pick(n=name):
                cur_cat[0] = n; refresh_settings()
            for w in (item, txt, dot) + tuple(txt.winfo_children()):
                w.bind("<Button-1>", lambda e, p=pick: p())
        tk.Label(set_cats, text="点分类只看这一类\n开关整行都能点", font=F(9),
                 fg=P[0]["sub"], bg=P[0]["side"], anchor="w").pack(
                     side="bottom", fill="x", padx=18, pady=16)
        for w in set_inner.winfo_children():
            w.destroy()
        pad = tk.Frame(set_inner, bg=P[0]["bg"]); pad.pack(fill="both", expand=True, padx=22, pady=10)
        cat = cur_cat[0]
        tk.Label(pad, text=cat, font=F(16, True), fg=P[0]["ink"], bg=P[0]["bg"],
                 anchor="w").pack(fill="x", pady=(4, 8))
        if cat == "模型":
            tk.Label(pad, text="密钥只存本机，Windows 上加密保存", font=F(10),
                     fg=P[0]["sub"], bg=P[0]["bg"], anchor="e").pack(fill="x")
            for name, (url, model, caps) in PRESETS.items():
                c = card(pad)
                sel = cfg.get("preset") == name
                def make_right(f, name=name, url=url, model=model):
                    RButton(f, "编辑", lambda: edit_model(name, url, model),
                            bg=P[0]["soft"], fg=P[0]["primary"], width=72,
                            height=34).pack(side="right")
                    for cap in reversed(caps):
                        lb = tk.Label(f, text=f" {cap} ", font=F(10), fg=P[0]["teal"],
                                      bg="#e8f4f6")
                        lb.pack(side="right", padx=4)
                row(c, ("✓ " if sel else "○ ") + name,
                    model or "自己填地址和模型", right=make_right)
            edit_area = tk.Frame(pad, bg=P[0]["bg"]); edit_area.pack(fill="x", pady=8)
            def edit_model(name, url, model):
                for w in edit_area.winfo_children():
                    w.destroy()
                c = card(edit_area)
                vars_ = {}
                fields = [("接口地址", "base_url", url if cfg.get("preset") != name else cfg.get("base_url", url), ""),
                          ("模型", "model", model if cfg.get("preset") != name else cfg.get("model", model), ""),
                          ("密钥", "api_key", cfg.get("api_key", "") if cfg.get("preset") == name else "", "*")]
                for label, key, val, show_ in fields:
                    f = tk.Frame(c, bg=P[0]["card"]); f.pack(fill="x", padx=18, pady=8)
                    tk.Label(f, text=label, font=F(11), fg=P[0]["ink"],
                             bg=P[0]["card"], width=10, anchor="w").pack(side="left")
                    v = tk.StringVar(value=val); vars_[key] = v
                    tk.Entry(f, textvariable=v, font=F(11), show=show_, relief="flat",
                             bg=P[0]["bg"], fg=P[0]["ink"],
                             insertbackground=P[0]["ink"]).pack(
                                 side="left", fill="x", expand=True, ipady=7)
                def save():
                    cfg["preset"] = name
                    for k, v in vars_.items():
                        cfg[k] = v.get().strip()
                    save_cfg(cfg); refresh_model_btn(); refresh_settings()
                    messagebox.showinfo("AP", "已保存，密钥只存本机")
                RButton(c, "保存并使用", save, width=140, height=40).pack(pady=12)
            edit_model(cfg.get("preset", "智谱 GLM"),
                       *PRESETS.get(cfg.get("preset", "智谱 GLM"), ("", "", []))[:2])
        elif cat == "记忆":
            c = card(pad)
            row(c, "长期记忆", f"共 {len(MEMORY.items)} 条",
                right=lambda f: RButton(f, "查看", lambda: messagebox.showinfo(
                    "长期记忆", MEMORY.list()), bg=P[0]["soft"],
                    fg=P[0]["primary"], width=72, height=34).pack(side="right"))
            divider(c)
            def clear_mem():
                if messagebox.askyesno("清空记忆", "长期记忆全部清空？"):
                    MEMORY.clear(); refresh_settings()
            row(c, "清空记忆", "", title_color=P[0]["red"],
                right=lambda f: RButton(f, "清空", clear_mem, bg=P[0]["soft"],
                                        fg=P[0]["primary"], width=72,
                                        height=34).pack(side="right"))
        elif cat == "工具":
            tk.Label(pad, text="关掉就不调用", font=F(10), fg=P[0]["sub"],
                     bg=P[0]["bg"], anchor="e").pack(fill="x")
            c = card(pad)
            items = [("web", "联网搜索", "查实时信息"),
                     ("file", "文件与检索", "读写、搜索、grep、局部改、压缩"),
                     ("dev", "开发与终端", "Git 状态/差异/日志、本地 Shell（确认门禁）"),
                     ("system", "电脑与桌面控制", "进程、服务、窗口、剪贴板、UI、Clash")]
            for i, (key, title, sub) in enumerate(items):
                if i:
                    divider(c)
                def make_switch(f, key=key):
                    switch(f, lambda: cfg["tools"].get(key, True),
                           lambda v: (cfg["tools"].__setitem__(key, v), save_cfg(cfg)))
                row(c, title, sub, right=make_switch,
                    command=lambda key=key: (cfg["tools"].__setitem__(
                        key, not cfg["tools"].get(key, True)), save_cfg(cfg), refresh_settings()))
            tk.Label(pad, text="MCP 动态工具服务器（HTTP / STDIO）", font=F(11, True),
                     fg=P[0]["ink"], bg=P[0]["bg"]).pack(anchor="w", pady=(14, 4))
            mc = card(pad)
            servers = MCP_REGISTRY.list_servers()
            if not servers:
                row(mc, "暂无已配置 MCP 服务器", "支持本机 STDIO 命令或 HTTPS/localhost HTTP")
            else:
                for idx, srv in enumerate(servers):
                    if idx:
                        divider(mc)
                    sname = srv["name"]
                    sub = f"{srv['transport'].upper()} · 工具 {srv['tool_count']} 个 · " + (
                        srv.get("url") or " ".join(srv.get("command") or [])
                    )[:60]
                    def _srv_actions(f, sname=sname, en=bool(srv.get("enabled", True))):
                        def _toggle():
                            MCP_REGISTRY.set_enabled(sname, not en)
                            refresh_settings()
                        def _sync():
                            try:
                                ok_n, bad_n = MCP_REGISTRY.sync_server(sname)
                                messagebox.showinfo("MCP", f"同步完成：接入 {ok_n} 个，拒绝 {bad_n} 个")
                            except Exception as exc:
                                messagebox.showerror("MCP", f"同步失败：{exc}")
                            refresh_settings()
                        def _del():
                            MCP_REGISTRY.remove_server(sname)
                            refresh_settings()
                        RButton(f, "开" if en else "关", _toggle, bg=P[0]["soft"],
                                fg=P[0]["primary"], width=44, height=28).pack(side="left", padx=2)
                        RButton(f, "同步", _sync, bg=P[0]["soft"],
                                fg=P[0]["primary"], width=52, height=28).pack(side="left", padx=2)
                        RButton(f, "删", _del, bg=P[0]["soft"],
                                fg=P[0]["red"], width=38, height=28).pack(side="left", padx=2)
                    row(mc, sname, sub, right=_srv_actions)
            add_f = tk.Frame(pad, bg=P[0]["bg"]); add_f.pack(fill="x", pady=(8, 0))
            m_name = tk.StringVar()
            m_type = tk.StringVar(value="http")
            m_target = tk.StringVar()
            tk.Entry(add_f, textvariable=m_name, width=12).pack(side="left", padx=(0, 6))
            tk.OptionMenu(add_f, m_type, "http", "stdio").pack(side="left", padx=(0, 6))
            tk.Entry(add_f, textvariable=m_target, width=30).pack(side="left", padx=(0, 6), fill="x", expand=True)
            def _add_mcp():
                n = m_name.get().strip()
                tr = m_type.get().strip()
                tgt = m_target.get().strip()
                try:
                    if tr == "http":
                        MCP_REGISTRY.upsert_server(n, "http", url=tgt)
                    else:
                        import shlex
                        MCP_REGISTRY.upsert_server(n, "stdio", command=shlex.split(tgt))
                    refresh_settings()
                except Exception as exc:
                    messagebox.showerror("MCP", str(exc))
            RButton(add_f, "添加 MCP", _add_mcp, width=92, height=32).pack(side="left")
        elif cat == "Clash":
            mgr = clash_manager()
            if mgr is None:
                c = card(pad)
                row(c, "Clash 模块缺失", "更新电脑端程序后再试")
            else:
                ok_st, status_text = mgr.status()
                c = card(pad)
                status_lines = status_text.split("\n")
                for i, line in enumerate(status_lines):
                    if line.startswith("系统代理："):
                        continue
                    if i:
                        divider(c)
                    row(c, line, "")
                divider(c)
                proxy_cfg = mgr.load_cfg()
                proxy_managed = bool(proxy_cfg.get("system_proxy_by_us"))
                proxy_on = proxy_managed
                if getattr(mgr, "proxy_store", None) is not None:
                    try:
                        proxy_on = bool(int(mgr.proxy_store.read().get("ProxyEnable") or 0))
                    except Exception:
                        pass
                proxy_state = "已开启" if proxy_on else "未开启"
                proxy_note = ("AP 正在管理" if proxy_managed else
                              ("系统中已有代理设置" if proxy_on else "不会修改原有代理设置"))
                def toggle_system_proxy():
                    clash_act("proxy-off" if proxy_managed and proxy_on else "proxy-on")
                row(c, "系统代理", proxy_state + " · " + proxy_note,
                    right=lambda f: RButton(
                        f, "关闭代理" if proxy_managed and proxy_on else "开启代理",
                        toggle_system_proxy, bg=P[0]["soft"],
                        fg=P[0]["primary"], width=104, height=34).pack(side="right"))
                sub_var = tk.StringVar(value="")
                c2 = card(pad)
                f = tk.Frame(c2, bg=P[0]["card"]); f.pack(fill="x", padx=18, pady=10)
                tk.Label(f, text="订阅链接", font=F(11), fg=P[0]["ink"],
                         bg=P[0]["card"], width=10, anchor="w").pack(side="left")
                tk.Entry(f, textvariable=sub_var, font=F(11), relief="flat",
                         bg=P[0]["bg"], fg=P[0]["ink"],
                         insertbackground=P[0]["ink"]).pack(
                             side="left", fill="x", expand=True, ipady=7)
                def clash_act(action, arg=None):
                    def run():
                        if action == "setup":
                            ok1, m1 = mgr.set_subscription_url(sub_var.get())
                            if not ok1:
                                root.after(0, lambda: messagebox.showinfo("Clash", m1))
                                return
                            ok2, m2 = mgr.update_subscription()
                            msg = m1 + "\n" + m2
                        elif action == "import":
                            from tkinter import filedialog
                            path = filedialog.askopenfilename(
                                title="选订阅配置文件")
                            if not path:
                                return
                            ok2, msg = mgr.import_subscription_file(path)
                        else:
                            ok2, msg = mgr.handle(action)
                        root.after(0, lambda: (messagebox.showinfo("Clash", msg),
                                               refresh_settings()))
                    threading.Thread(target=run, daemon=True).start()
                btns = tk.Frame(pad, bg=P[0]["bg"]); btns.pack(fill="x", pady=10)
                clash_actions = (("保存订阅并更新", "setup"), ("本地导入", "import"),
                                 ("启动", "start"), ("停止", "stop"),
                                 ("更新订阅", "update"), ("测连通", "test"))
                for index, (label, act) in enumerate(clash_actions):
                    action_button = RButton(
                        btns, label, lambda a=act: clash_act(a),
                        bg=P[0]["soft"], fg=P[0]["primary"],
                        width=150, height=38)
                    action_button.grid(row=index // 2, column=index % 2,
                                       padx=4, pady=4, sticky="ew")
                btns.grid_columnconfigure(0, weight=1)
                btns.grid_columnconfigure(1, weight=1)
                tk.Label(pad, text="订阅链接只存本机，不走手机远程通道",
                         font=F(9), fg=P[0]["sub"], bg=P[0]["bg"],
                         anchor="w").pack(fill="x", padx=4)
        elif cat == "后台":
            c = card(pad)
            hotkey_ready = bool(global_hotkey[0] is not None
                                and global_hotkey[0].registered)
            row(c, "彻底隐藏", "隐藏主窗口、任务栏入口、系统托盘和迷你图标；AP 后台服务继续运行")
            divider(c)
            row(c, "恢复显示快捷键", "Ctrl + Alt + Shift + A")
            divider(c)
            row(c, "快捷键状态", "已注册，可随时恢复" if hotkey_ready
                else (global_hotkey[0].error if global_hotkey[0] else "正在初始化"))
            tk.Label(pad,
                     text="使用方法：在聊天页点“彻底隐藏”，或按 Ctrl + Alt + Shift + A。"
                          "\\n隐藏后再次按同一组合键即可恢复 AP 窗口。"
                          "\\n隐藏只收起界面，不退出程序；手机连接、后台服务和正在运行的任务会继续。"
                          "\\n如果快捷键注册失败，AP 会阻止彻底隐藏，避免窗口无法找回。",
                     font=F(10), fg=P[0]["sub"], bg=P[0]["bg"],
                     justify="left", wraplength=720).pack(anchor="w", padx=8, pady=(12, 14))
            actions = tk.Frame(pad, bg=P[0]["bg"])
            actions.pack(fill="x", pady=(0, 8))
            RButton(actions, "立即彻底隐藏", hide_completely,
                    bg=P[0]["soft"], fg=P[0]["primary"],
                    width=150, height=38).pack(side="left")
        elif cat == "外观":
            c = card(pad)
            def toggle_theme():
                cfg["theme"] = "深色" if cfg.get("theme") != "深色" else "浅色"
                save_cfg(cfg)
                messagebox.showinfo("AP", "主题已保存，重启后生效")
                refresh_settings()
            row(c, "主题", "", right=lambda f: RButton(
                f, cfg.get("theme", "浅色"), toggle_theme, bg=P[0]["soft"],
                fg=P[0]["primary"], width=84, height=34).pack(side="right"))
            divider(c)
            def toggle_font():
                cfg["font_size"] = "大" if cfg.get("font_size") != "大" else "标准"
                FS[0] = 12 if cfg["font_size"] == "大" else 11
                save_cfg(cfg); render_chat(); refresh_settings()
            row(c, "字号", "", right=lambda f: RButton(
                f, cfg.get("font_size", "标准"), toggle_font, bg=P[0]["soft"],
                fg=P[0]["primary"], width=84, height=34).pack(side="right"))
        else:
            c = card(pad)
            row(c, "版本", "", right=lambda f: tk.Label(
                f, text=f"v{VERSION}", font=F(11), fg=P[0]["sub"],
                bg=P[0]["card"]).pack(side="right"))
            divider(c)
            row(c, "检查更新", "自动校验差分包；失败时回退完整安装包", right=lambda f: RButton(
                f, "检查", check_pc_update,
                bg=P[0]["soft"], fg=P[0]["primary"], width=72,
                height=34).pack(side="right"))

    # ----- 手机连接 / 电脑控制入口：统一使用主遥控服务的 16 位配对码 -----
    con_v = views["connect"]
    con_head = tk.Frame(con_v, bg=P[0]["bg"])
    con_head.pack(fill="x", padx=22, pady=(16, 10))
    RButton(con_head, "‹ 返回", lambda: show_view("chat"), bg=P[0]["soft"],
            fg=P[0]["primary"], width=84, height=34).pack(side="left")
    tk.Label(con_head, text="手机控制电脑", font=F(17, True),
             fg=P[0]["ink"], bg=P[0]["bg"]).pack(side="left", padx=14)
    con_body = tk.Frame(con_v, bg=P[0]["bg"])
    con_body.pack(fill="both", expand=True)
    con_cv, con_inner = scroll_area(con_body, P[0]["bg"])
    screen_status_ref = [None]
    device_chat_ref = [None]
    device_chat_last = [""]

    def refresh_connect():
        for w in con_inner.winfo_children():
            w.destroy()
        pad = tk.Frame(con_inner, bg=P[0]["bg"])
        pad.pack(fill="both", expand=True, padx=26, pady=16)
        ips = REMOTE_STATUS.get("ips") or []
        host = ips[0] if ips else lan_ip()
        address = "%s:%d" % (host, LAN_PORT)
        code = str(REMOTE_STATUS.get("pair_code") or pc_core.CFG.get("pair_code") or "")
        grouped_code = "-".join(code[i:i + 4] for i in range(0, len(code), 4))
        screen_enabled = bool(pc_core.CFG.get("allow_screen_view", True))
        control_enabled = bool(pc_core.CFG.get("allow_phone_control", True))

        hero = tk.Frame(pad, bg="#25294a", highlightbackground="#454b78",
                        highlightthickness=1)
        hero.pack(fill="x", pady=(0, 10))
        hero_left = tk.Frame(hero, bg="#25294a")
        hero_left.pack(side="left", fill="both", expand=True, padx=20, pady=16)
        tk.Label(hero_left, text="AP 设备互联", font=F(18, True),
                 fg="#ffffff", bg="#25294a").pack(anchor="w")
        tk.Label(hero_left, text="这台电脑作为主机，手机配对后即可查看桌面、操作电脑与传输数据。",
                 font=F(10), fg="#c8cce8", bg="#25294a",
                 wraplength=620, justify="left").pack(anchor="w", pady=(5, 10))
        route_text = "局域网：" + str(REMOTE_STATUS.get("lan", "未启动"))
        cloud_text = "云端：" + str(REMOTE_STATUS.get("cloud", "未启动"))
        tk.Label(hero_left, text="●  " + route_text + "     ◉  " + cloud_text,
                 font=F(9, True), fg="#a9e8c2", bg="#25294a").pack(anchor="w")
        hero_right = tk.Frame(hero, bg="#25294a")
        hero_right.pack(side="right", padx=20, pady=16)
        tk.Label(hero_right, text="主机设备", font=F(9),
                 fg="#c8cce8", bg="#25294a").pack(anchor="e")
        tk.Label(hero_right, text=platform.node() or "AP PC",
                 font=F(13, True), fg="#ffffff", bg="#25294a").pack(anchor="e", pady=(3, 0))

        card_top = card(pad)
        tk.Label(card_top, text="手机扫码，或输入配对码",
                 font=F(15, True), fg=P[0]["ink"], bg=P[0]["card"]).pack(
                     anchor="w", padx=18, pady=(16, 4))
        tk.Label(card_top, text="扫码最快；也可手动输入 16 位配对码。局域网优先，跨网络使用已配置的中转通道。",
                 font=F(10), fg=P[0]["sub"], bg=P[0]["card"]).pack(
                     anchor="w", padx=18, pady=(0, 12))
        row_frame = tk.Frame(card_top, bg=P[0]["card"])
        row_frame.pack(fill="x", padx=18, pady=(0, 16))
        qr_frame = tk.Frame(row_frame, bg="white", width=190, height=190,
                            highlightbackground=P[0]["line"], highlightthickness=1)
        qr_frame.pack(side="left", padx=(0, 22))
        qr_frame.pack_propagate(False)
        payload = json.dumps({"app": "AP2", "kind": "pc",
                              "address": address, "code": code},
                             ensure_ascii=False, separators=(",", ":"))
        try:
            import qrcode
            from PIL import ImageTk
            qr_image = qrcode.make(payload).resize((176, 176))
            qr_photo = ImageTk.PhotoImage(qr_image)
            qr_label = tk.Label(qr_frame, image=qr_photo, bg="white")
            qr_label.image = qr_photo
            qr_label.pack(expand=True)
        except Exception:
            tk.Label(qr_frame, text="二维码组件不可用\n可手动输入配对信息",
                     font=F(10), fg=P[0]["sub"], bg="white",
                     justify="center").pack(expand=True)

        info = tk.Frame(row_frame, bg=P[0]["card"])
        info.pack(side="left", fill="both", expand=True)
        tk.Label(info, text="电脑局域网地址", font=F(10),
                 fg=P[0]["sub"], bg=P[0]["card"]).pack(anchor="w")
        tk.Label(info, text=address, font=F(13, True),
                 fg=P[0]["ink"], bg=P[0]["card"]).pack(anchor="w", pady=(2, 12))
        tk.Label(info, text="16 位安全配对码", font=F(10),
                 fg=P[0]["sub"], bg=P[0]["card"]).pack(anchor="w")
        tk.Label(info, text=grouped_code or "正在生成…", font=(FONT, 22, "bold"),
                 fg=P[0]["primary"], bg=P[0]["card"]).pack(anchor="w", pady=(2, 8))
        actions = tk.Frame(info, bg=P[0]["card"])
        actions.pack(anchor="w", pady=6)
        RButton(actions, "复制地址", lambda: (
            root.clipboard_clear(), root.clipboard_append(address)),
            bg=P[0]["soft"], fg=P[0]["primary"], width=92, height=34).pack(side="left", padx=(0, 6))
        RButton(actions, "复制配对码", lambda: (
            root.clipboard_clear(), root.clipboard_append(code)),
            bg=P[0]["soft"], fg=P[0]["primary"], width=104, height=34).pack(side="left")
        def rotate_code():
            if not messagebox.askyesno("更换配对码",
                    "更换后旧配对码立即失效，手机需要重新配对。继续吗？"):
                return
            new_code = pc_core.new_pair_code()
            pc_core.CFG["pair_code"] = new_code
            pc_core.CFG["pair_code_rotated_at"] = int(time.time())
            pc_core._save_config(pc_core.CFG)
            REMOTE_STATUS["pair_code"] = new_code
            refresh_connect()
        RButton(info, "更换配对码", rotate_code, bg=P[0]["card"],
                fg=P[0]["red"], width=108, height=34,
                outline=P[0]["line"]).pack(anchor="w", pady=(8, 0))

        status_card = card(pad)
        tk.Label(status_card, text="连接与控制状态", font=F(14, True),
                 fg=P[0]["ink"], bg=P[0]["card"]).pack(anchor="w", padx=18, pady=(14, 8))
        tk.Label(status_card, text="局域网：" + str(REMOTE_STATUS.get("lan", "未启动")),
                 font=F(10), fg=P[0]["sub"], bg=P[0]["card"]).pack(anchor="w", padx=18, pady=3)
        tk.Label(status_card, text="云端：" + str(REMOTE_STATUS.get("cloud", "未启动")),
                 font=F(10), fg=P[0]["sub"], bg=P[0]["card"]).pack(anchor="w", padx=18, pady=3)
        tk.Label(status_card, text="电脑：" + platform.node(),
                 font=F(10), fg=P[0]["sub"], bg=P[0]["card"]).pack(anchor="w", padx=18, pady=3)
        screen_status = tk.Label(status_card, text="",
                 font=F(10, True), fg=P[0]["green"], bg=P[0]["card"])
        screen_status.pack(anchor="w", padx=18, pady=(4, 12))
        screen_status_ref[0] = screen_status

        control_card = card(pad)
        phone_name = str(pc_core.CFG.get("phone_name") or "尚未配对手机")
        tk.Label(control_card, text="手机远程权限 · " + phone_name, font=F(14, True),
                 fg=P[0]["ink"], bg=P[0]["card"]).pack(anchor="w", padx=18, pady=(14, 8))
        row(control_card, "允许手机发送电脑指令",
            "关闭后手机仍可查看连接状态，但不能执行电脑操作",
            right=lambda f: switch(
                f, lambda: bool(pc_core.CFG.get("allow_phone_control", True)),
                lambda v: set_remote_option("allow_phone_control", v)))
        divider(control_card)
        row(control_card, "允许手机查看电脑屏幕",
            "手机打开实时画面时才采集；离开画面后停止请求",
            right=lambda f: switch(
                f, lambda: bool(pc_core.CFG.get("allow_screen_view", True)),
                lambda v: set_remote_option("allow_screen_view", v)))
        tk.Label(pad, text="屏幕画面仅通过已配对的签名通道传输，不保存截图文件。",
                 font=F(9), fg=P[0]["sub"], bg=P[0]["bg"]).pack(
                     anchor="w", padx=4, pady=(8, 8))

        device_chat_card = card(pad)
        tk.Label(device_chat_card, text="设备对话与执行回执", font=F(14, True),
                 fg=P[0]["ink"], bg=P[0]["card"]).pack(
                     anchor="w", padx=18, pady=(14, 4))
        tk.Label(device_chat_card,
                 text="这里记录已配对手机发来的指令、电脑是否执行成功，以及拒绝原因。不会记录配对密钥。",
                 font=F(9), fg=P[0]["sub"], bg=P[0]["card"],
                 wraplength=680, justify="left").pack(
                     anchor="w", padx=18, pady=(0, 8))
        chat_text = tk.Text(device_chat_card, height=9, wrap="word",
                            font=F(9), relief="flat",
                            bg=P[0]["soft"], fg=P[0]["ink"],
                            padx=10, pady=8, state="disabled")
        chat_text.pack(fill="x", padx=14, pady=(0, 14))
        device_chat_ref[0] = chat_text
        device_chat_last[0] = ""
        pc2pc = card(pad)
        tk.Label(pc2pc, text="两台电脑实时远程（同局域网直连 · 免费 · 无需服务器）",
                 font=F(12, True), fg=P[0]["ink"], bg=P[0]["card"]).pack(
                     anchor="w", padx=18, pady=(14, 4))
        tk.Label(pc2pc, text="输入另一台 AP 电脑的局域网地址（如 192.168.1.20:8765）和 16 位配对码，实时看桌面并回传鼠标键盘；手机端复用同一 /screen/stream 与 /input 协议。",
                 font=F(9), fg=P[0]["sub"], bg=P[0]["card"],
                 wraplength=680, justify="left").pack(anchor="w", padx=18, pady=(0, 8))
        form = tk.Frame(pc2pc, bg=P[0]["card"])
        form.pack(fill="x", padx=18, pady=(0, 14))
        peer_addr = tk.StringVar(value=f"{host}:{LAN_PORT}")
        peer_code = tk.StringVar(value="")
        tk.Label(form, text="目标地址", font=F(9), fg=P[0]["sub"], bg=P[0]["card"]).pack(side="left")
        tk.Entry(form, textvariable=peer_addr, width=20).pack(side="left", padx=(6, 12))
        tk.Label(form, text="配对码", font=F(9), fg=P[0]["sub"], bg=P[0]["card"]).pack(side="left")
        tk.Entry(form, textvariable=peer_code, width=20, show="*").pack(side="left", padx=(6, 12))
        def _launch_remote():
            try:
                ap2_remote_desktop.open_remote_viewer(
                    root, peer_addr.get(), peer_code.get(),
                    on_error=lambda msg: messagebox.showerror("远程桌面", msg)
                )
            except Exception as exc:
                messagebox.showerror("远程桌面", str(exc))
        RButton(form, "连接并远程控制", _launch_remote, width=136, height=34).pack(side="left")

    def set_remote_option(key, value):
        pc_core.CFG[key] = bool(value)
        pc_core._save_config(pc_core.CFG)
        refresh_connect()

    def update_device_chat():
        widget = device_chat_ref[0]
        if widget is not None and widget.winfo_exists():
            try:
                rows = ap2_transport.device_chat_history(80)
                rendered = []
                for item in rows:
                    stamp = str(item.get("at") or "")
                    device = str(item.get("device") or "已配对手机")
                    command = str(item.get("command") or "设备请求")
                    ok = bool(item.get("ok"))
                    result = str(item.get("result") or "")
                    rendered.append(
                        f"[{stamp}] {device} · {command}\\n"
                        f"{'执行成功' if ok else '执行失败/已拒绝'}：{result}"
                    )
                value = "\\n\\n".join(rendered) if rendered else (
                    "暂无设备消息。手机发来指令或看屏/操控请求后，会在这里显示执行回执。"
                )
                if value != device_chat_last[0]:
                    widget.configure(state="normal")
                    widget.delete("1.0", "end")
                    widget.insert("1.0", value)
                    widget.configure(state="disabled")
                    device_chat_last[0] = value
            except Exception as exc:
                pc_core.log("device chat refresh failed: %s" % exc)
        root.after(1500, update_device_chat)

    def update_screen_status():
        label = screen_status_ref[0]
        if label is not None and label.winfo_exists():
            if not pc_core.CFG.get("allow_screen_view", True):
                text, color = "● 屏幕共享已关闭", P[0]["red"]
            else:
                last = float(REMOTE_STATUS.get("screen_last_request", 0) or 0)
                active = last > 0 and time.time() - last < 8
                text = "● 手机正在查看电脑桌面" if active else "○ 等待手机打开实时画面"
                color = P[0]["green"] if active else P[0]["sub"]
            label.configure(text=text, fg=color)
        root.after(1500, update_screen_status)

    refresh_model_btn(); refresh_list(); render_chat(); show_view("chat")
    root.after(1500, update_screen_status)
    root.after(1200, update_device_chat)
    # 验收/截图钩子：AP_PC_VIEW=settings|connect|chat，AP_PC_SHOT=路径.png
    view = os.environ.get("AP_PC_VIEW")
    if view in views:
        show_view(view)
    shot = os.environ.get("AP_PC_SHOT")
    if shot:
        def grab():
            root.update_idletasks(); root.update()
            try:
                from PIL import ImageGrab
                x, y = root.winfo_rootx(), root.winfo_rooty()
                img = ImageGrab.grab(bbox=(x, y, x + root.winfo_width(),
                                           y + root.winfo_height()))
                img.save(shot)
            except Exception as e:
                Path(shot + ".err").write_text(str(e))
            if os.environ.get("AP_PC_EXIT_AFTER_SHOT"):
                root.destroy()
        root.after(900, grab)
    entry.focus()
    global_hotkey[0] = ap2_hotkey.GlobalHotkey(_global_hotkey_callback)
    global_hotkey[0].start()
    root.mainloop()

# 兼容用户/桌面快捷方式误直接启动 ap2_gui.py：统一回到 ap2_pc.py
# 正式入口，保证配置加载、单实例和 8765 遥控服务按同一顺序启动。
if __name__ == "__main__":
    raise SystemExit(pc_core.main())

