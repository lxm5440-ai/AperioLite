# PC-native developer & desktop superpower tools for AP2 PC Agent.
# Supplements existing 15 tools with workspace grep/patch, git inspection,
# local shell execution, and unified bindings to the tested 75-kind pc_core layer.
from __future__ import annotations

import os
import re
import subprocess
from pathlib import Path
from typing import Any, Callable, Dict, List, Tuple

_SKIP_DIRS = {".git", "node_modules", "__pycache__", ".venv", "venv", "build", "dist"}
_MAX_GREP_MATCHES = 80
_MAX_GREP_FILE_BYTES = 2 * 1024 * 1024
_SYSTEM_PREFIXES = (
    r"c:\windows",
    r"c:\program files",
    r"c:\program files (x86)",
    "/etc/",
    "/usr/",
    "/bin/",
    "/sbin/",
    "/system/",
)


def _safe_path(p: str) -> Path:
    return Path(os.path.expandvars(os.path.expanduser(p or "~"))).resolve()


def _is_system_path(p: Path) -> bool:
    s = str(p).lower().replace("/", os.sep)
    return any(s.startswith(pref.lower().replace("/", os.sep)) for pref in _SYSTEM_PREFIXES)


def tool_file_grep(pattern: str, root: str = "~",
                   case_sensitive: bool = False,
                   glob_ext: str = "") -> str:
    """Fast recursive text/regex search across a local workspace directory."""
    if not pattern:
        return "未完成：搜索内容不能为空"
    base = _safe_path(root)
    if not base.exists():
        return f"未完成：目录不存在 {base}"
    flags = 0 if case_sensitive else re.IGNORECASE
    try:
        rx = re.compile(pattern, flags)
    except re.error:
        rx = re.compile(re.escape(pattern), flags)

    ext_filter = glob_ext.strip().lower()
    if ext_filter and not ext_filter.startswith("."):
        ext_filter = "." + ext_filter

    hits: List[str] = []
    files_to_scan = [base] if base.is_file() else []
    if not files_to_scan:
        for dirpath, dirnames, filenames in os.walk(base):
            dirnames[:] = [d for d in dirnames if d not in _SKIP_DIRS]
            for fn in filenames:
                if ext_filter and not fn.lower().endswith(ext_filter):
                    continue
                files_to_scan.append(Path(dirpath) / fn)

    for fp in files_to_scan:
        if len(hits) >= _MAX_GREP_MATCHES:
            break
        try:
            if fp.stat().st_size > _MAX_GREP_FILE_BYTES:
                continue
            text = fp.read_text(encoding="utf-8", errors="ignore")
        except Exception:
            continue
        for lineno, line in enumerate(text.splitlines(), 1):
            if rx.search(line):
                rel = str(fp)
                hits.append(f"{rel}:{lineno}: {line.strip()[:180]}")
                if len(hits) >= _MAX_GREP_MATCHES:
                    break

    if not hits:
        return f"未找到匹配「{pattern}」的内容（范围：{base}）"
    suffix = "\n…（结果已截断）" if len(hits) >= _MAX_GREP_MATCHES else ""
    return f"找到 {len(hits)} 处匹配：\n" + "\n".join(hits) + suffix


def tool_file_patch(path: str, old: str, new: str,
                    replace_all: bool = False) -> str:
    """Safely patch an existing text file via exact old -> new replacement."""
    if not path:
        return "未完成：文件路径不能为空"
    if not old:
        return "未完成：原文本 old 不能为空"
    fp = _safe_path(path)
    if _is_system_path(fp):
        return f"已拦下：不允许修改系统目录文件 {fp}"
    if not fp.is_file():
        return f"未完成：文件不存在 {fp}"
    content = fp.read_text(encoding="utf-8", errors="replace")
    count = content.count(old)
    if count == 0:
        return f"未完成：在 {fp} 中未找到完全匹配的旧文本"
    if count > 1 and not replace_all:
        return f"未完成：找到 {count} 处匹配，请提供更多上下文或显式传 replace_all=true"
    updated = content.replace(old, new) if replace_all else content.replace(old, new, 1)
    fp.write_text(updated, encoding="utf-8")
    replaced = count if replace_all else 1
    return f"已修改 {fp}（替换 {replaced} 处）"


def _run_git(args: List[str], cwd: str = ".", timeout: int = 15) -> str:
    work = _safe_path(cwd)
    if not work.exists():
        return f"未完成：目录不存在 {work}"
    try:
        proc = subprocess.run(
            ["git"] + args,
            cwd=str(work),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
        )
    except FileNotFoundError:
        return "未完成：当前电脑未安装 git"
    except subprocess.TimeoutExpired:
        return f"未完成：git 命令超时（>{timeout}s）"
    out = (proc.stdout or "").strip()
    err = (proc.stderr or "").strip()
    if proc.returncode != 0:
        return f"未完成（exit {proc.returncode}）：{err or out or 'git 执行失败'}"
    return out[:6000] if out else "（无输出）"


def tool_git_status(cwd: str = ".") -> str:
    return _run_git(["status", "--short", "--branch"], cwd=cwd)


def tool_git_diff(cwd: str = ".", staged: bool = False, path: str = "") -> str:
    args = ["diff"]
    if staged:
        args.append("--cached")
    if path.strip():
        args.extend(["--", path.strip()])
    return _run_git(args, cwd=cwd)


def tool_git_log(cwd: str = ".", limit: int = 15) -> str:
    n = max(1, min(50, int(limit or 15)))
    return _run_git(["log", "--oneline", f"-n{n}"], cwd=cwd)


def tool_shell_exec(command: str, cwd: str = ".", timeout: int = 30) -> str:
    """Execute a local shell command (gated by confirmation in agent loop)."""
    if not (command or "").strip():
        return "未完成：命令不能为空"
    work = _safe_path(cwd)
    if not work.exists():
        return f"未完成：工作目录不存在 {work}"
    t = max(1, min(120, int(timeout or 30)))
    try:
        proc = subprocess.run(
            command,
            shell=True,
            cwd=str(work),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=t,
        )
    except subprocess.TimeoutExpired:
        return f"未完成：命令超时（>{t}s）"
    except Exception as exc:
        return f"未完成：命令执行失败：{exc}"
    parts = []
    if (proc.stdout or "").strip():
        parts.append(proc.stdout.strip())
    if (proc.stderr or "").strip():
        parts.append("[stderr]\n" + proc.stderr.strip())
    body = "\n".join(parts) or "（无输出）"
    prefix = f"exit={proc.returncode}\n"
    return (prefix + body)[:6000]


def _fn(name: str, desc: str, props: Dict[str, Any], required: List[str] = ()) -> Dict[str, Any]:
    params: Dict[str, Any] = {"type": "object", "properties": props}
    if required:
        params["required"] = list(required)
    return {"type": "function", "function": {"name": name, "description": desc, "parameters": params}}


EXTRA_TOOLS: List[Dict[str, Any]] = [
    # Developer & workspace tools
    _fn("file_grep", "递归搜索本地目录中的文件内容（支持正则或普通文本）",
        {"pattern": {"type": "string", "description": "要搜索的文本或正则"},
         "root": {"type": "string", "description": "搜索目录，默认 ~"},
         "case_sensitive": {"type": "boolean"},
         "glob_ext": {"type": "string", "description": "可选后缀过滤，如 .py / .kt"}},
        ["pattern"]),
    _fn("file_patch", "按精确原文本局部修改文件（避免整文件重写）",
        {"path": {"type": "string"}, "old": {"type": "string"}, "new": {"type": "string"},
         "replace_all": {"type": "boolean"}},
        ["path", "old", "new"]),
    _fn("git_status", "查看本地仓库 git status（分支与改动文件）",
        {"cwd": {"type": "string"}}),
    _fn("git_diff", "查看本地仓库 git diff 代码差异",
        {"cwd": {"type": "string"}, "staged": {"type": "boolean"}, "path": {"type": "string"}}),
    _fn("git_log", "查看本地仓库最近提交记录",
        {"cwd": {"type": "string"}, "limit": {"type": "integer"}}),
    _fn("shell_exec", "在电脑本地执行终端/Shell 命令（执行前必须确认）",
        {"command": {"type": "string"}, "cwd": {"type": "string"}, "timeout": {"type": "integer"}},
        ["command"]),
    # Reused 75-kind pc_core desktop capabilities
    _fn("dir_size", "查看指定目录占用空间大小", {"path": {"type": "string"}}, ["path"]),
    _fn("recent_files", "查看目录内最近修改的文件", {"path": {"type": "string"}}),
    _fn("file_hash", "计算本地文件 SHA256 哈希值", {"path": {"type": "string"}}, ["path"]),
    _fn("file_copy", "复制本地文件（源|目标）", {"text": {"type": "string"}}, ["text"]),
    _fn("file_rename", "重命名或移动本地文件（源|目标）", {"text": {"type": "string"}}, ["text"]),
    _fn("file_mkdir", "创建本地目录", {"path": {"type": "string"}}, ["path"]),
    _fn("file_trash", "将文件移到回收站（执行前确认）", {"path": {"type": "string"}}, ["path"]),
    _fn("file_reveal", "在系统资源管理器中定位并显示文件", {"path": {"type": "string"}}, ["path"]),
    _fn("zip_create", "把文件或目录打包为 zip（源|目标.zip）", {"text": {"type": "string"}}, ["text"]),
    _fn("zip_extract", "解压 zip 文件（压缩包|目标目录）", {"text": {"type": "string"}}, ["text"]),
    _fn("disk_info", "查看电脑磁盘分区和剩余空间", {}),
    _fn("battery_info", "查看电脑电池电量和充电状态", {}),
    _fn("network_info", "查看电脑网卡与本机 IP 信息", {}),
    _fn("wifi_info", "查看当前 WiFi 连接信息", {}),
    _fn("net_ping", "Ping 测试目标主机连通性与延迟", {"target": {"type": "string"}}, ["target"]),
    _fn("uptime", "查看电脑开机运行时长", {}),
    _fn("services_list", "列出电脑系统服务（可按关键词筛选）", {"q": {"type": "string"}}),
    _fn("service_control", "启动/停止/重启系统服务（如 start Spooler，需确认）",
        {"text": {"type": "string"}}, ["text"]),
    _fn("kill_process", "结束指定进程或 PID（需确认）", {"target": {"type": "string"}}, ["target"]),
    _fn("clipboard_set", "将文本写入电脑剪贴板", {"text": {"type": "string"}}, ["text"]),
    _fn("clipboard_image", "读取或设置电脑剪贴板图片", {"text": {"type": "string"}}),
    _fn("notify", "发送桌面系统通知（标题|内容）", {"text": {"type": "string"}}, ["text"]),
    _fn("volume_control", "调节电脑系统音量（up/down/mute/0-100）", {"text": {"type": "string"}}, ["text"]),
    _fn("brightness_control", "调节电脑屏幕亮度（0-100）", {"text": {"type": "string"}}, ["text"]),
    _fn("media_control", "控制电脑媒体播放（play/pause/next/prev）", {"text": {"type": "string"}}, ["text"]),
    _fn("ui_tree", "查看当前桌面窗口的 UI 控件树", {"text": {"type": "string"}}),
    _fn("ui_read", "读取当前桌面窗口 UI 文本", {"text": {"type": "string"}}),
    _fn("ui_click", "按控件名点击桌面界面元素", {"name": {"type": "string"}}, ["name"]),
    _fn("ui_set_text", "向桌面界面输入框填写文本（控件名|文本）", {"text": {"type": "string"}}, ["text"]),
    _fn("browser_search", "在电脑默认浏览器里搜索关键词", {"q": {"type": "string"}}, ["q"]),
    _fn("browser_fetch", "抓取网页文本内容", {"url": {"type": "string"}}, ["url"]),
    _fn("open_path", "使用系统默认程序打开本地文件或应用", {"path": {"type": "string"}}, ["path"]),
    _fn("download_url", "下载指定 URL 到 AP 接收目录（需确认）", {"url": {"type": "string"}}, ["url"]),
    _fn("plugin_list", "列出电脑端已安装插件", {}),
    _fn("plugin_run", "运行指定电脑端插件（需确认）", {"name": {"type": "string"}}, ["name"]),
    _fn("clash_status", "查看或操作内置 Clash 状态（status/start/stop/test）", {"text": {"type": "string"}}),
    _fn("memory_list", "查看电脑端当前保存的长期记忆列表", {}),
    _fn("pc_capabilities", "查看电脑端当前可用的内置工具、开发工具与 MCP 动态工具概览", {}),
]

EXTRA_TOOL_GROUP: Dict[str, Any] = {
    "file_grep": "file", "file_patch": "file", "dir_size": "file",
    "recent_files": "file", "file_hash": "file", "file_copy": "file",
    "file_rename": "file", "file_mkdir": "file", "file_trash": "file",
    "file_reveal": "file", "zip_create": "file", "zip_extract": "file",
    "git_status": "dev", "git_diff": "dev", "git_log": "dev", "shell_exec": "dev",
    "disk_info": "system", "battery_info": "system", "network_info": "system",
    "wifi_info": "system", "net_ping": "system", "uptime": "system",
    "services_list": "system", "service_control": "system", "kill_process": "system",
    "clipboard_set": "system", "clipboard_image": "system", "notify": "system",
    "volume_control": "system", "brightness_control": "system", "media_control": "system",
    "ui_tree": "system", "ui_read": "system", "ui_click": "system", "ui_set_text": "system",
    "open_path": "system", "download_url": "web", "browser_search": "web",
    "browser_fetch": "web", "plugin_list": "system", "plugin_run": "system",
    "clash_status": "system", "memory_list": None, "pc_capabilities": None,
}


def build_extra_dispatch(
    pc_tool: Callable[[str, str], str],
    memory_list_fn: Callable[[], str],
    capabilities_fn: Callable[[], str],
) -> Dict[str, Callable[[Dict[str, Any]], str]]:
    return {
        "file_grep": lambda a: tool_file_grep(
            a.get("pattern", ""), a.get("root", "~"),
            bool(a.get("case_sensitive", False)), a.get("glob_ext", "")
        ),
        "file_patch": lambda a: tool_file_patch(
            a.get("path", ""), a.get("old", ""), a.get("new", ""),
            bool(a.get("replace_all", False))
        ),
        "git_status": lambda a: tool_git_status(a.get("cwd", ".")),
        "git_diff": lambda a: tool_git_diff(
            a.get("cwd", "."), bool(a.get("staged", False)), a.get("path", "")
        ),
        "git_log": lambda a: tool_git_log(a.get("cwd", "."), int(a.get("limit") or 15)),
        "shell_exec": lambda a: tool_shell_exec(
            a.get("command", ""), a.get("cwd", "."), int(a.get("timeout") or 30)
        ),
        "dir_size": lambda a: pc_tool("dir-size", a.get("path", "")),
        "recent_files": lambda a: pc_tool("recent-files", a.get("path", "")),
        "file_hash": lambda a: pc_tool("file-hash", a.get("path", "")),
        "file_copy": lambda a: pc_tool("copy-file", a.get("text", "")),
        "file_rename": lambda a: pc_tool("rename", a.get("text", "")),
        "file_mkdir": lambda a: pc_tool("mkdir", a.get("path", "")),
        "file_trash": lambda a: pc_tool("trash-file", a.get("path", "")),
        "file_reveal": lambda a: pc_tool("reveal", a.get("path", "")),
        "zip_create": lambda a: pc_tool("zip", a.get("text", "")),
        "zip_extract": lambda a: pc_tool("unzip", a.get("text", "")),
        "disk_info": lambda a: pc_tool("disk", ""),
        "battery_info": lambda a: pc_tool("battery", ""),
        "network_info": lambda a: pc_tool("network", ""),
        "wifi_info": lambda a: pc_tool("wifi", ""),
        "net_ping": lambda a: pc_tool("net-ping", a.get("target", "")),
        "uptime": lambda a: pc_tool("uptime", ""),
        "services_list": lambda a: pc_tool("services", a.get("q", "")),
        "service_control": lambda a: pc_tool("service-control", a.get("text", "")),
        "kill_process": lambda a: pc_tool("kill-process", a.get("target", "")),
        "clipboard_set": lambda a: pc_tool("clipboard-set", a.get("text", "")),
        "clipboard_image": lambda a: pc_tool("clipboard-image", a.get("text", "")),
        "notify": lambda a: pc_tool("notify", a.get("text", "")),
        "volume_control": lambda a: pc_tool("volume", a.get("text", "")),
        "brightness_control": lambda a: pc_tool("brightness", a.get("text", "")),
        "media_control": lambda a: pc_tool("media", a.get("text", "")),
        "ui_tree": lambda a: pc_tool("ui-tree", a.get("text", "")),
        "ui_read": lambda a: pc_tool("ui-read", a.get("text", "")),
        "ui_click": lambda a: pc_tool("ui-click", a.get("name", "")),
        "ui_set_text": lambda a: pc_tool("ui-set-text", a.get("text", "")),
        "browser_search": lambda a: pc_tool("browser-search", a.get("q", "")),
        "browser_fetch": lambda a: pc_tool("browser-fetch", a.get("url", "")),
        "open_path": lambda a: pc_tool("open", a.get("path", "")),
        "download_url": lambda a: pc_tool("download", a.get("url", "")),
        "plugin_list": lambda a: pc_tool("plugin-list", ""),
        "plugin_run": lambda a: pc_tool("plugin-run", a.get("name", "")),
        "clash_status": lambda a: pc_tool("clash", a.get("text", "status")),
        "memory_list": lambda a: memory_list_fn(),
        "pc_capabilities": lambda a: capabilities_fn(),
    }
