# AP2 PC MCP dynamic tool client (STDIO + HTTP JSON-RPC 2.0)
# Aligns with mobile McpDynamicTools required-parameter safety contract:
# if a required parameter cannot be mapped safely, the whole tool is rejected
# rather than silently downgrading required fields to optional.
from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import threading
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple

MAX_SCHEMA_DEPTH = 8
MAX_SCHEMA_CHARS = 32768
ALLOWED_TYPES = {"object", "string", "number", "integer", "boolean", "array"}
ALLOWED_FORMATS = {"date", "date-time", "time", "uri", "email"}
EMPTY_SCHEMA: Dict[str, Any] = {"type": "object", "properties": {}}


def _slug(value: str, limit: int = 18) -> str:
    s = re.sub(r"[^a-zA-Z0-9_-]+", "_", (value or "").strip().lower()).strip("_")
    return (s or "item")[:limit]


def _stable_hash(value: str, length: int = 6) -> str:
    return hashlib.sha256(value.encode("utf-8", "ignore")).hexdigest()[:length]


def tool_name_for(server_name: str, remote_name: str) -> str:
    prefix = "mcp_" + _slug(server_name, 16) + "_"
    suffix = "_" + _stable_hash(f"{server_name}|{remote_name}", 6)
    avail = max(1, 64 - len(prefix) - len(suffix))
    body = _slug(remote_name, avail)
    return (prefix + body + suffix)[:64]


def _exceeds_depth(node: Any, depth: int = 0) -> bool:
    if depth > MAX_SCHEMA_DEPTH:
        return True
    if not isinstance(node, dict):
        return False
    props = node.get("properties")
    if isinstance(props, dict):
        for child in props.values():
            if _exceeds_depth(child, depth + 1):
                return True
    items = node.get("items")
    if isinstance(items, dict) and _exceeds_depth(items, depth + 1):
        return True
    one_of = node.get("oneOf")
    if isinstance(one_of, list):
        if not (1 <= len(one_of) <= 4):
            return True
        for alt in one_of:
            if not isinstance(alt, dict) or _exceeds_depth(alt, depth + 1):
                return True
    return False


def _sanitize_node(node: Any, depth: int = 0) -> Optional[Dict[str, Any]]:
    if depth > MAX_SCHEMA_DEPTH or not isinstance(node, dict):
        return None
    one_of = node.get("oneOf")
    if isinstance(one_of, list):
        if len(one_of) != 2 or not all(isinstance(x, dict) for x in one_of):
            return None
        has_str = any(x.get("type") == "string" for x in one_of)
        has_str_arr = any(
            x.get("type") == "array"
            and isinstance(x.get("items"), dict)
            and x["items"].get("type") == "string"
            for x in one_of
        )
        if not (has_str and has_str_arr):
            return None
        out: Dict[str, Any] = {"type": "array", "items": {"type": "string"}}
        desc = str(node.get("description") or "").strip()[:240]
        if desc:
            out["description"] = desc
        return out

    declared = node.get("type", "")
    if declared in ALLOWED_TYPES:
        t = declared
    elif not declared and ("properties" in node or "required" in node):
        t = "object"
    else:
        return None

    out = {"type": t}
    desc = str(node.get("description") or "").strip()[:240]
    if desc:
        out["description"] = desc
    fmt = node.get("format")
    if isinstance(fmt, str) and fmt in ALLOWED_FORMATS:
        out["format"] = fmt
    for bound in ("minimum", "maximum"):
        v = node.get(bound)
        if isinstance(v, (int, float)) and not isinstance(v, bool):
            out[bound] = v
    if "default" in node and node["default"] is not None:
        dv = node["default"]
        if isinstance(dv, str) and len(dv) <= 240:
            out["default"] = dv
        elif isinstance(dv, (bool, int, float)):
            out["default"] = dv
    enum = node.get("enum")
    if isinstance(enum, list):
        if not (1 <= len(enum) <= 128):
            return None
        safe_enum = []
        for item in enum:
            if isinstance(item, str) and len(item) <= 1024:
                safe_enum.append(item)
            elif isinstance(item, (bool, int, float)):
                safe_enum.append(item)
            else:
                return None
        out["enum"] = safe_enum

    if t == "array":
        items = node.get("items")
        if items is not None:
            safe_items = _sanitize_node(items, depth + 1)
            if safe_items is None:
                return None
            out["items"] = safe_items

    if t == "object":
        raw_req = node.get("required", [])
        if raw_req is None:
            raw_req = []
        if not isinstance(raw_req, list) or not all(isinstance(x, str) for x in raw_req):
            return None
        req_set = {x.strip() for x in raw_req if x.strip()}

        raw_props = node.get("properties", {})
        if raw_props is None:
            raw_props = {}
        if not isinstance(raw_props, dict):
            return None

        safe_props: Dict[str, Any] = {}
        for k, v in raw_props.items():
            if not isinstance(k, str) or not k.strip():
                continue
            sanitized = _sanitize_node(v, depth + 1)
            if sanitized is None:
                # Required field cannot be mapped -> reject whole schema!
                if k in req_set:
                    return None
                # Optional unsupported field may be safely dropped.
                continue
            safe_props[k] = sanitized

        # Every required field must survive sanitization.
        if any(r not in safe_props for r in req_set):
            return None

        out["properties"] = safe_props
        if req_set:
            out["required"] = [r for r in raw_req if r in safe_props]
    return out


def sanitize_input_schema_or_none(raw: Any) -> Optional[Dict[str, Any]]:
    """Validate & whitelist an MCP tool inputSchema.
    Returns None if the schema exceeds limits or drops any required field."""
    try:
        if isinstance(raw, str):
            if len(raw) > MAX_SCHEMA_CHARS:
                return None
            source = json.loads(raw)
        elif isinstance(raw, dict):
            dumped = json.dumps(raw, ensure_ascii=False)
            if len(dumped) > MAX_SCHEMA_CHARS:
                return None
            source = raw
        elif raw is None:
            return dict(EMPTY_SCHEMA)
        else:
            return None
    except Exception:
        return None

    if not isinstance(source, dict) or _exceeds_depth(source, 0):
        return None
    sanitized = _sanitize_node(source, 0)
    if sanitized is None or sanitized.get("type") != "object":
        return None
    return sanitized


def _is_allowed_http_url(url: str) -> bool:
    try:
        parsed = urllib.parse.urlparse(url.strip())
    except Exception:
        return False
    if parsed.scheme == "https" and parsed.netloc:
        return True
    if parsed.scheme == "http" and parsed.hostname in ("127.0.0.1", "localhost", "::1"):
        return True
    return False


def _rpc_http(url: str, payload: Dict[str, Any], headers: Optional[Dict[str, str]] = None,
              timeout: int = 30) -> Dict[str, Any]:
    if not _is_allowed_http_url(url):
        raise ValueError("MCP HTTP 地址仅允许 https:// 或本机 localhost/127.0.0.1")
    req_headers = {"Content-Type": "application/json", "Accept": "application/json"}
    if headers:
        req_headers.update({str(k): str(v) for k, v in headers.items()})
    req = urllib.request.Request(
        url,
        data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
        headers=req_headers,
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read().decode("utf-8", "replace")
    return json.loads(raw)


def _rpc_stdio(command: List[str], messages: List[Dict[str, Any]],
               env_extra: Optional[Dict[str, str]] = None,
               cwd: Optional[str] = None,
               timeout: int = 30) -> List[Dict[str, Any]]:
    if not command or not all(isinstance(c, str) and c for c in command):
        raise ValueError("MCP STDIO 命令为空")
    env = dict(os.environ)
    if env_extra:
        env.update({str(k): str(v) for k, v in env_extra.items()})
    proc = subprocess.Popen(
        command,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        cwd=cwd or None,
        env=env,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    try:
        inp = "\n".join(json.dumps(m, ensure_ascii=False) for m in messages) + "\n"
        out, err = proc.communicate(input=inp, timeout=timeout)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.communicate()
        raise TimeoutError(f"MCP STDIO 超时（>{timeout}s）")
    responses: List[Dict[str, Any]] = []
    for line in out.splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            obj = json.loads(line)
            if isinstance(obj, dict) and ("result" in obj or "error" in obj):
                responses.append(obj)
        except Exception:
            continue
    if not responses and err.strip():
        raise RuntimeError(f"MCP STDIO 无有效响应：{err.strip()[:240]}")
    return responses


def _init_message(req_id: int = 1) -> Dict[str, Any]:
    return {
        "jsonrpc": "2.0",
        "id": req_id,
        "method": "initialize",
        "params": {
            "protocolVersion": "2024-11-05",
            "capabilities": {},
            "clientInfo": {"name": "AperioLite-PC", "version": "2.4"},
        },
    }


def _extract_mcp_text(result_obj: Any) -> str:
    if isinstance(result_obj, dict):
        content = result_obj.get("content")
        if isinstance(content, list):
            parts = []
            for item in content:
                if isinstance(item, dict) and item.get("type") == "text":
                    parts.append(str(item.get("text") or ""))
            if parts:
                return "\n".join(parts)
        return json.dumps(result_obj, ensure_ascii=False)
    return str(result_obj)


class McpRegistry:
    """Manages enabled HTTP & STDIO MCP servers and caches validated tools."""

    def __init__(self, config_path: Optional[Path] = None,
                 on_change: Optional[Callable[[], None]] = None):
        self._lock = threading.RLock()
        self._config_path = config_path
        self._on_change = on_change
        self._servers: Dict[str, Dict[str, Any]] = {}
        self._cached_tools: Dict[str, List[Dict[str, Any]]] = {}
        self._tool_routes: Dict[str, Tuple[str, str]] = {}
        if config_path and config_path.exists():
            self.load()

    def _notify(self) -> None:
        if self._on_change:
            try:
                self._on_change()
            except Exception:
                pass

    def load(self) -> None:
        if not self._config_path or not self._config_path.exists():
            return
        try:
            data = json.loads(self._config_path.read_text(encoding="utf-8"))
        except Exception:
            return
        with self._lock:
            self._servers = data.get("servers", {}) if isinstance(data, dict) else {}
            self._cached_tools = data.get("cached_tools", {}) if isinstance(data, dict) else {}
            self._rebuild_routes()
        self._notify()

    def save(self) -> None:
        if not self._config_path:
            return
        with self._lock:
            payload = {"servers": self._servers, "cached_tools": self._cached_tools}
        self._config_path.parent.mkdir(parents=True, exist_ok=True)
        self._config_path.write_text(
            json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8"
        )

    def _rebuild_routes(self) -> None:
        routes: Dict[str, Tuple[str, str]] = {}
        for sname, cfg in self._servers.items():
            if not cfg.get("enabled", True):
                continue
            for item in self._cached_tools.get(sname, []):
                local_name = item.get("local_name")
                remote_name = item.get("remote_name")
                if local_name and remote_name:
                    routes[local_name] = (sname, remote_name)
        self._tool_routes = routes

    def list_servers(self) -> List[Dict[str, Any]]:
        with self._lock:
            return [dict(v, name=k, tool_count=len(self._cached_tools.get(k, [])))
                    for k, v in self._servers.items()]

    def upsert_server(self, name: str, transport: str, url: str = "",
                      command: Optional[List[str]] = None,
                      headers: Optional[Dict[str, str]] = None,
                      env: Optional[Dict[str, str]] = None,
                      cwd: str = "", enabled: bool = True) -> None:
        name = (name or "").strip()
        if not name:
            raise ValueError("MCP 服务器名称不能为空")
        if transport not in ("http", "stdio"):
            raise ValueError("MCP transport 仅支持 http 或 stdio")
        if transport == "http" and not _is_allowed_http_url(url):
            raise ValueError("HTTP MCP 仅允许 https:// 或本机 localhost/127.0.0.1")
        if transport == "stdio" and not command:
            raise ValueError("STDIO MCP 必须提供 command 列表")
        with self._lock:
            self._servers[name] = {
                "transport": transport,
                "url": url.strip(),
                "command": list(command or []),
                "headers": dict(headers or {}),
                "env": dict(env or {}),
                "cwd": cwd.strip(),
                "enabled": bool(enabled),
            }
            self._rebuild_routes()
        self.save()
        self._notify()

    def set_enabled(self, name: str, enabled: bool) -> bool:
        with self._lock:
            if name not in self._servers:
                return False
            self._servers[name]["enabled"] = bool(enabled)
            self._rebuild_routes()
        self.save()
        self._notify()
        return True

    def remove_server(self, name: str) -> bool:
        with self._lock:
            existed = self._servers.pop(name, None) is not None
            self._cached_tools.pop(name, None)
            self._rebuild_routes()
        if existed:
            self.save()
            self._notify()
        return existed

    def register_cached_tools(self, server_name: str,
                              raw_tools: List[Dict[str, Any]]) -> Tuple[int, int]:
        """Validate & cache tools/list entries for a server.
        Returns (accepted_count, rejected_count)."""
        accepted: List[Dict[str, Any]] = []
        rejected = 0
        for raw in raw_tools:
            if not isinstance(raw, dict):
                rejected += 1
                continue
            rname = str(raw.get("name") or "").strip()
            if not rname:
                rejected += 1
                continue
            schema = sanitize_input_schema_or_none(raw.get("inputSchema"))
            if schema is None:
                rejected += 1
                continue
            desc = str(raw.get("description") or "").strip()[:400]
            local_name = tool_name_for(server_name, rname)
            accepted.append({
                "local_name": local_name,
                "remote_name": rname,
                "description": f"[MCP·{server_name}] {desc}" if desc else f"[MCP·{server_name}] {rname}",
                "parameters": schema,
            })
        with self._lock:
            self._cached_tools[server_name] = accepted
            self._rebuild_routes()
        self.save()
        self._notify()
        return len(accepted), rejected

    def sync_server(self, server_name: str, timeout: int = 30) -> Tuple[int, int]:
        with self._lock:
            cfg = dict(self._servers.get(server_name) or {})
        if not cfg:
            raise KeyError(f"未找到 MCP 服务器：{server_name}")
        if not cfg.get("enabled", True):
            return 0, 0
        list_req = {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}}
        if cfg["transport"] == "http":
            resp = _rpc_http(cfg["url"], list_req, cfg.get("headers"), timeout=timeout)
        else:
            resps = _rpc_stdio(
                cfg["command"],
                [_init_message(1), {"jsonrpc": "2.0", "method": "notifications/initialized"}, list_req],
                env_extra=cfg.get("env"),
                cwd=cfg.get("cwd") or None,
                timeout=timeout,
            )
            resp = next((r for r in resps if r.get("id") == 2), resps[-1])
        if "error" in resp:
            raise RuntimeError(f"MCP tools/list 失败：{resp['error']}")
        raw_tools = (resp.get("result") or {}).get("tools") or []
        return self.register_cached_tools(server_name, raw_tools)

    def openai_tools(self) -> List[Dict[str, Any]]:
        out: List[Dict[str, Any]] = []
        with self._lock:
            for sname, cfg in self._servers.items():
                if not cfg.get("enabled", True):
                    continue
                for item in self._cached_tools.get(sname, []):
                    out.append({
                        "type": "function",
                        "function": {
                            "name": item["local_name"],
                            "description": item["description"],
                            "parameters": item["parameters"],
                        },
                    })
        return out

    def has_tool(self, local_name: str) -> bool:
        with self._lock:
            return local_name in self._tool_routes

    def call_tool(self, local_name: str, arguments: Dict[str, Any],
                  timeout: int = 30) -> str:
        with self._lock:
            route = self._tool_routes.get(local_name)
            if not route:
                raise KeyError(f"MCP 工具不存在或服务器已停用：{local_name}")
            sname, rname = route
            cfg = dict(self._servers.get(sname) or {})
        if not cfg.get("enabled", True):
            raise RuntimeError(f"MCP 服务器已停用：{sname}")
        call_req = {
            "jsonrpc": "2.0",
            "id": 2,
            "method": "tools/call",
            "params": {"name": rname, "arguments": arguments or {}},
        }
        if cfg["transport"] == "http":
            resp = _rpc_http(cfg["url"], call_req, cfg.get("headers"), timeout=timeout)
        else:
            resps = _rpc_stdio(
                cfg["command"],
                [_init_message(1), {"jsonrpc": "2.0", "method": "notifications/initialized"}, call_req],
                env_extra=cfg.get("env"),
                cwd=cfg.get("cwd") or None,
                timeout=timeout,
            )
            resp = next((r for r in resps if r.get("id") == 2), resps[-1])
        if "error" in resp:
            return f"MCP 调用失败：{resp['error']}"
        return _extract_mcp_text(resp.get("result"))
