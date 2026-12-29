# Unified 4-layer tool discovery for AP2 PC.
# Mirrors mobile ModelShortlist architecture:
#   1. Complete eligible catalog (built-in + desktop-native + dynamic MCP)
#   2. Clause-level negation-aware scoring (no 4-char window bug)
#   3. pick() + widen_once() over the full catalog (never truncated to leftovers)
#   4. Safety/risk tags (READ / WRITE / CONFIRM) kept separate from discovery
from __future__ import annotations

import re
from typing import Any, Dict, Iterable, List, Optional, Sequence, Set, Tuple

DEFAULT_PICK_LIMIT = 48
MAX_PICKED = 128

CLAUSE_BOUNDARIES = set("，,、；;。！!？?")
CONTRAST_MARKERS = ("但是", "但", "不过", "而是", "改为", "换成", "改成")
NEGATION_MARKERS = ("不要", "不用", "不是", "不许", "别", "无需", "禁止", "不包括", "除了")

# Natural spoken Chinese / English aliases aligned with mobile & PC tasks.
SPOKEN_NAMES: Dict[str, Tuple[str, ...]] = {
    "web_search": ("搜索", "搜一下", "查一下", "联网查", "新闻", "天气", "股价", "汇率"),
    "web_fetch": ("读网页", "抓网页", "打开链接看", "读取网址"),
    "github_trending": ("GitHub热门", "今日热门", "热门项目", "趋势榜"),
    "file_list": ("列目录", "列文件", "看文件夹", "有哪些文件"),
    "file_read": ("读文件", "看文件", "打开文件看", "读取内容"),
    "file_write": ("写文件", "保存文件", "保存为", "新建文件"),
    "file_patch": ("改文件", "替换代码", "局部修改", "打补丁", "修改某几行"),
    "file_grep": ("搜代码", "搜文件内容", "全局搜索", "查找文本", "grep"),
    "file_search": ("找文件", "搜文件", "文件在哪"),
    "file_hash": ("哈希", "校验值", "sha256", "md5"),
    "file_copy": ("复制文件", "拷贝文件"),
    "file_rename": ("重命名", "移动文件", "改文件名"),
    "file_mkdir": ("新建文件夹", "创建目录"),
    "file_trash": ("移到回收站", "扔回收站", "删除文件", "删文件"),
    "file_reveal": ("在资源管理器显示", "打开所在文件夹", "定位文件"),
    "dir_size": ("文件夹多大", "目录大小", "占用空间"),
    "recent_files": ("最近文件", "刚改的文件", "最新文件"),
    "zip_create": ("压缩", "打包zip", "打包成压缩包"),
    "zip_extract": ("解压", "解压缩"),
    "git_status": ("git状态", "仓库状态", "改了哪些文件", "工作区状态"),
    "git_diff": ("git diff", "代码差异", "改动对比", "看修改"),
    "git_log": ("git日志", "提交记录", "最近提交"),
    "shell_exec": ("终端", "命令行", "跑命令", "执行命令", "powershell", "shell", "脚本"),
    "system_info": ("电脑状态", "系统状态", "现在几点", "配置信息"),
    "disk_info": ("磁盘", "硬盘", "C盘", "D盘", "剩余空间"),
    "battery_info": ("电量", "电池", "充电"),
    "network_info": ("网络信息", "IP地址", "本机IP", "网卡"),
    "wifi_info": ("WiFi", "wifi", "无线网"),
    "net_ping": ("ping", "测网络", "连通性", "延迟"),
    "uptime": ("开机多久", "运行时间"),
    "process_list": ("进程", "任务管理器", "什么在跑", "占用CPU"),
    "process_info": ("进程详情", "查PID"),
    "kill_process": ("结束进程", "杀进程", "强关程序"),
    "services_list": ("服务列表", "系统服务"),
    "service_control": ("启动服务", "停止服务", "重启服务"),
    "window_list": ("窗口列表", "打开了哪些窗口", "桌面窗口"),
    "clipboard_get": ("读剪贴板", "剪贴板内容", "刚复制的"),
    "clipboard_set": ("复制到剪贴板", "写入剪贴板"),
    "clipboard_image": ("剪贴板图片", "图片剪贴板"),
    "screenshot": ("截屏", "截图", "桌面截图"),
    "notify": ("弹通知", "桌面通知", "提醒我"),
    "volume_control": ("音量", "静音", "大声点", "小声点"),
    "brightness_control": ("亮度", "屏幕太亮", "屏幕太暗"),
    "media_control": ("暂停音乐", "下一首", "播放", "切歌"),
    "browser_open": ("打开网页", "浏览器打开", "打开网站"),
    "browser_search": ("浏览器搜索", "用浏览器搜"),
    "browser_fetch": ("浏览器抓网页", "抓页面"),
    "ui_tree": ("界面元素", "控件树", "窗口控件"),
    "ui_read": ("读界面", "读取窗口文字"),
    "ui_click": ("点击界面", "点按钮", "点一下"),
    "ui_set_text": ("界面填字", "输入框填写"),
    "open_path": ("打开应用", "打开程序", "打开文件"),
    "download_url": ("下载文件", "下载链接"),
    "memory_put": ("记住", "长期记忆", "记下来"),
    "memory_list": ("看记忆", "记忆列表", "你记得什么"),
    "plugin_list": ("插件列表", "有哪些插件"),
    "plugin_run": ("运行插件", "执行插件"),
    "clash_status": ("Clash", "clash", "代理状态", "系统代理"),
    "pc_capabilities": ("你能做什么", "能力清单", "有哪些工具"),
}

ALWAYS_SHOWN = (
    "web_search", "file_list", "file_read", "file_write",
    "file_grep", "file_search", "git_status", "shell_exec",
    "system_info", "process_list", "memory_put", "memory_list",
)

# Risk classification (safe auto-retry allowed ONLY for READ).
RISK_READ = "READ"
RISK_WRITE = "WRITE"
RISK_CONFIRM = "CONFIRM"

CONFIRM_TOOLS: Set[str] = {
    "shell_exec", "kill_process", "service_control",
    "file_trash", "plugin_run", "download_url",
}
WRITE_TOOLS: Set[str] = {
    "file_write", "file_patch", "file_copy", "file_rename",
    "file_mkdir", "zip_create", "zip_extract", "clipboard_set",
    "volume_control", "brightness_control", "media_control",
    "ui_click", "ui_set_text", "open_path", "browser_open",
    "browser_search", "notify", "memory_put",
}


def risk_of(tool_name: str) -> str:
    if tool_name in CONFIRM_TOOLS:
        return RISK_CONFIRM
    if tool_name in WRITE_TOOLS or tool_name.startswith("mcp_"):
        return RISK_WRITE
    return RISK_READ


def is_negated_in_clause(text: str, idx: int, needle: str) -> bool:
    if needle.startswith("别"):
        return False
    clause_start = 0
    for i in range(idx - 1, -1, -1):
        if text[i] in CLAUSE_BOUNDARIES:
            clause_start = i + 1
            break
    prefix = text[clause_start:idx]
    for marker in CONTRAST_MARKERS:
        pos = prefix.rfind(marker)
        if pos >= 0:
            prefix = prefix[pos + len(marker):]
    return any(m in prefix for m in NEGATION_MARKERS)


def has_positive_occurrence(text: str, needle: str) -> bool:
    if len(needle) < 2:
        return False
    low_t = text.lower()
    low_n = needle.lower()
    idx = low_t.find(low_n)
    while idx >= 0:
        if not is_negated_in_clause(low_t, idx, low_n):
            return True
        idx = low_t.find(low_n, idx + 1)
    return False


def _occurrence_score(text: str, needle: str, weight: int) -> int:
    if len(needle) < 2:
        return 0
    low_t = text.lower()
    low_n = needle.lower()
    idx = low_t.find(low_n)
    if idx < 0:
        return 0
    saw_negated = False
    while idx >= 0:
        if not is_negated_in_clause(low_t, idx, low_n):
            return weight
        saw_negated = True
        idx = low_t.find(low_n, idx + 1)
    return -weight if saw_negated else 0


def _grams(text: str) -> Set[str]:
    out: Set[str] = set()
    low = (text or "").lower()
    for word in re.findall(r"[a-z0-9_]{2,}", low):
        out.add(word)
    for seg in re.findall(r"[\u4e00-\u9fff]{2,}", low):
        if len(seg) == 2:
            out.add(seg)
        else:
            for i in range(len(seg) - 1):
                out.add(seg[i:i + 2])
    return out


def match_score(user_text: str, tool: Dict[str, Any],
                user_grams: Optional[Set[str]] = None) -> int:
    fn = tool.get("function") or {}
    name = str(fn.get("name") or "")
    desc = str(fn.get("description") or "")
    ug = user_grams if user_grams is not None else _grams(user_text)
    score = 0
    for phrase in SPOKEN_NAMES.get(name, ()):
        score += _occurrence_score(user_text, phrase, 12)
    score += _occurrence_score(user_text, name, 40)
    desc_grams = _grams(desc[:1200])
    score += min(8, len(ug & desc_grams))
    name_parts = {p for p in name.lower().split("_") if len(p) >= 3}
    score += len(ug & name_parts) * 2
    return score


def _category_of(name: str) -> str:
    if name.startswith("mcp_"):
        return "mcp"
    if name.startswith("git_") or name in ("shell_exec", "file_patch", "file_grep"):
        return "dev"
    if name.startswith(("file_", "zip_")) or name in ("dir_size", "recent_files"):
        return "file"
    if name.startswith(("web_", "browser_")) or name in ("github_trending", "download_url"):
        return "web"
    if name.startswith("memory_"):
        return "memory"
    return "system"


def _diverse_fill(catalog: Sequence[Dict[str, Any]],
                  exclude: Set[str]) -> List[Dict[str, Any]]:
    buckets: Dict[str, List[Dict[str, Any]]] = {}
    for t in catalog:
        name = t["function"]["name"]
        if name in exclude:
            continue
        buckets.setdefault(_category_of(name), []).append(t)
    out: List[Dict[str, Any]] = []
    added = True
    while added:
        added = False
        for bucket in buckets.values():
            if bucket:
                out.append(bucket.pop(0))
                added = True
    return out


def build_catalog(
    base_tools: Sequence[Dict[str, Any]],
    mcp_tools: Sequence[Dict[str, Any]] = (),
    tool_groups: Optional[Dict[str, Optional[str]]] = None,
    group_switches: Optional[Dict[str, bool]] = None,
) -> List[Dict[str, Any]]:
    """Layer 1: deduplicated eligible catalog honoring user group switches."""
    groups = tool_groups or {}
    switches = group_switches or {}
    seen: Set[str] = set()
    out: List[Dict[str, Any]] = []
    for t in list(base_tools) + list(mcp_tools):
        fn = t.get("function") or {}
        name = str(fn.get("name") or "").strip()
        if not name or name in seen:
            continue
        grp = groups.get(name)
        if grp and not switches.get(grp, True):
            continue
        seen.add(name)
        out.append(t)
    return out


def pick(
    user_text: str,
    catalog: Sequence[Dict[str, Any]],
    keep_names: Iterable[str] = (),
    pick_limit: int = DEFAULT_PICK_LIMIT,
) -> List[Dict[str, Any]]:
    budget = DEFAULT_PICK_LIMIT if pick_limit <= 0 else min(MAX_PICKED, pick_limit)
    ug = _grams(user_text)
    by_name = {t["function"]["name"]: t for t in catalog}
    scored = sorted(
        ((t, match_score(user_text, t, ug)) for t in catalog),
        key=lambda x: x[1],
        reverse=True,
    )
    negated_names = {t["function"]["name"] for t, s in scored if s < 0}
    selected: List[Dict[str, Any]] = []
    selected_names: Set[str] = set()

    def offer(items: Iterable[Dict[str, Any]]) -> None:
        for t in items:
            if len(selected) >= budget:
                return
            name = t["function"]["name"]
            if name in selected_names or name in negated_names:
                continue
            selected.append(t)
            selected_names.add(name)

    # Explicit mentions first
    offer(t for t, s in scored if s >= 40)
    # Recently used tools
    offer(by_name[n] for n in keep_names if n in by_name)
    # Strong keyword/spoken matches
    offer(t for t, s in scored if s >= 6)
    # Desktop core skeleton
    offer(by_name[n] for n in ALWAYS_SHOWN if n in by_name)
    # Weak matches
    offer(t for t, s in scored if 1 <= s <= 5)
    # Diverse fill across categories (excluding negated)
    offer(_diverse_fill(catalog, selected_names | negated_names))
    return selected


def widen_once(
    user_text: str,
    catalog: Sequence[Dict[str, Any]],
    already_shown: Set[str],
    extra_count: int = 24,
) -> List[Dict[str, Any]]:
    if extra_count <= 0:
        return []
    eligible = [t for t in catalog if t["function"]["name"] not in already_shown]
    ug = _grams(user_text)
    scored = sorted(
        ((t, match_score(user_text, t, ug)) for t in eligible),
        key=lambda x: x[1],
        reverse=True,
    )
    negated_names = {t["function"]["name"] for t, s in scored if s < 0}
    ordered: List[Dict[str, Any]] = []
    ordered_names: Set[str] = set()

    def add(items: Iterable[Dict[str, Any]]) -> None:
        for t in items:
            name = t["function"]["name"]
            if name in ordered_names or name in negated_names:
                continue
            ordered.append(t)
            ordered_names.add(name)

    add(t for t, s in scored if s > 0)
    add(_diverse_fill(eligible, ordered_names | negated_names))
    return ordered[:min(extra_count, MAX_PICKED)]
