#!/usr/bin/env python3
# AP2 电脑端传输层（从 ap2_pc.py 拆出，2026-12-23 本地攒批）：
# 点对点打洞（STUN+UDP）、局域网直连 HTTP 服务、局域网 HMAC
# 签名防重放、配对二维码、单实例锁。命令执行本身走主模块
# core.execute；主模块全局（CFG/SECRET/DATA_DIR 等）经 core.
# 动态回查（见 ap2_protocol.CoreProxy），不 import ap2_pc
# 防双份状态。协议常量（端口/签名窗/上限）唯一真源
# protocol.json，经 ap2_protocol 读。
import base64
import hashlib
import hmac
import mimetypes
import json
import os
import platform
import re
import secrets
import socket
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

import ap2_protocol
import ap2_screen_capture

core = ap2_protocol.CoreProxy()


def codespace_public_url(port=None):
    """返回 Codespaces 端口转发地址；本地电脑返回空。"""
    name = os.environ.get("CODESPACE_NAME", "").strip()
    if not name:
        return ""
    domain = os.environ.get(
        "GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN",
        "app.github.dev").strip() or "app.github.dev"
    return "https://%s-%d.%s" % (name, port or core.LAN_PORT, domain)


def hmac_b64(data):
    raw = hmac.new(core.SECRET.encode(), data.encode(), hashlib.sha256).digest()
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


# ---------- 点对点打洞：STUN 找公网地址 + UDP 服务 ----------
def init_udp():
    if core.UDP is None:
        core.UDP = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        core.UDP.bind(("0.0.0.0", 0))
    return core.UDP


def stun_endpoint():
    udp = init_udp()
    tx = secrets.token_bytes(12)
    req = b"\x00\x01\x00\x00\x21\x12\xa4\x42" + tx
    udp.settimeout(3)
    udp.sendto(req, ("stun.l.google.com", 19302))
    data, _ = udp.recvfrom(512)
    i = 20
    while i + 4 <= len(data):
        typ = int.from_bytes(data[i:i + 2], "big")
        ln = int.from_bytes(data[i + 2:i + 4], "big")
        if typ == 0x0020 and ln >= 8:
            port = int.from_bytes(data[i + 6:i + 8], "big") ^ 0x2112
            ip = ".".join(str(data[i + 8 + k] ^
                              [0x21, 0x12, 0xA4, 0x42][k]) for k in range(4))
            return "%s:%d" % (ip, port)
        i += 4 + ((ln + 3) // 4) * 4
    return ""


_udp_seen = {}
_udp_seen_lock = threading.Lock()


def _nonce_ts_ok(nonce):
    """只查时间戳新鲜度，不记录：验签前调用不占缓存。"""
    try:
        ts = int(str(nonce).split("-")[0])
    except Exception:
        return False
    return abs(int(time.time() * 1000) - ts) <= LAN_AUTH_WINDOW_MS


def _nonce_fresh(nonce):
    """验签通过后才记录防重放：未授权包塞不进缓存、也烧不掉
    真包的 nonce。缓存设上限，满了先清过期、还满就拒新包。"""
    if not _nonce_ts_ok(nonce):
        return False
    now = int(time.time() * 1000)
    with _udp_seen_lock:
        for k in [k for k, v in _udp_seen.items()
                  if now - v > LAN_AUTH_WINDOW_MS]:
            del _udp_seen[k]
        if nonce in _udp_seen or len(_udp_seen) >= 4096:
            return False
        _udp_seen[nonce] = now
    return True


def udp_server():
    udp = init_udp()
    while True:
        try:
            udp.settimeout(None)
            data, addr = udp.recvfrom(65535)
            text = data.decode(errors="ignore")
            if text.startswith("AP2PING "):
                parts = text.split(" ")
                if (len(parts) == 3 and _nonce_ts_ok(parts[1])
                        and hmac.compare_digest(parts[2],
                                                hmac_b64(parts[1]))
                        and _nonce_fresh(parts[1])):
                    udp.sendto(("AP2PONG %s %s" % (
                        parts[1], hmac_b64(parts[1] + "pong"))).encode(),
                        addr)
                continue
            o = json.loads(text)
            nonce, kind, cmd = o["nonce"], o["kind"], o["text"]
            confirmed = bool(o.get("confirmed"))
            # confirmed 进签名：中间人把未确认改成已确认也过不了。
            # 先验签后记 nonce：未授权包不占防重放缓存
            if not _nonce_ts_ok(nonce):
                continue
            if not hmac.compare_digest(
                    str(o.get("auth") or ""),
                    hmac_b64(nonce + kind + cmd + str(confirmed).lower())):
                continue
            if not _nonce_fresh(nonce):
                continue
            ok, result = core.execute(kind, cmd, confirmed)
            udp_max = ap2_protocol.CONSTANTS["udp_payload_max"]
            if len(result) > udp_max:
                result = result[:udp_max - 100] + (
                    "…（结果太长已截断，共 %d 字）" % len(result))
            version = core.PC_VERSION
            caps = core.capabilities()
            protocol = core.ap2_protocol.PROTOCOL_VERSION
            # auth 保留旧字段供旧手机兼容；auth2 将能力/版本也纳入认证，
            # 避免 UDP 回包被篡改后诱导手机显示虚假的快捷能力。
            auth2_payload = (nonce + "|" +
                str(len(result.encode("utf-8"))) + ":" + result + "|" +
                str(ok).lower() + "|" + version + "|" + str(protocol) +
                "|" + ",".join(caps))
            udp.sendto(json.dumps({
                "ok": ok, "result": result, "version": version,
                "capabilities": caps, "protocol": protocol,
                "auth": hmac_b64(nonce + result + str(ok).lower()),
                "auth2": hmac_b64(auth2_payload)},
                ensure_ascii=False).encode(), addr)
        except Exception as e:
            core.log("udp error: %s" % e)


# ---------- 局域网直连：HTTP 服务 ----------
# 上限数值在 protocol.json limits（file-put 2MB 的 base64 约 2.7MB）
LAN_COMMAND_MAX = ap2_protocol.LIMITS["lan_command_max"]
LAN_UPLOAD_MAX = ap2_protocol.LIMITS["lan_upload_max"]


_lan_fails = [0, 0.0, 0.0]  # 失败次数, 锁定截止, 窗口起点
_lan_lock = threading.Lock()
# LAN 命令去重：requestId -> [摘要, 状态, ok, result, 时刻]
_lan_dedup = {}
_lan_dedup_lock = threading.Lock()
# LAN 上传配额预留（并发上传不互相绕过总配额）
_lan_upload_reserved = [0]
LAN_RECV_QUOTA = ap2_protocol.LIMITS["lan_recv_quota"]
_device_chat_lock = threading.Lock()


def device_chat_history(limit=100):
    """Return recent phone-to-PC requests and their actual execution receipts."""
    path = os.path.join(str(core.DATA_DIR), "ap2_device_chat.json")
    try:
        with _device_chat_lock:
            with open(path, "r", encoding="utf-8") as stream:
                rows = json.load(stream)
            if not isinstance(rows, list):
                return []
            return rows[-max(1, min(int(limit), 300)):]
    except (OSError, ValueError, TypeError):
        return []


def _record_device_chat(command, request_id, ok, result, device=None):
    """Persist a bounded, secret-free device conversation entry."""
    path = os.path.join(str(core.DATA_DIR), "ap2_device_chat.json")
    try:
        with _device_chat_lock:
            os.makedirs(os.path.dirname(path), exist_ok=True)
            try:
                with open(path, "r", encoding="utf-8") as stream:
                    rows = json.load(stream)
                if not isinstance(rows, list):
                    rows = []
            except (OSError, ValueError):
                rows = []
            command_text = str(command or "")
            if command_text.startswith("agent-chat-confirm ·"):
                command_text = "agent-chat-confirm · [一次性令牌已脱敏]"
            rows.append({
                "at": time.strftime("%Y-%m-%d %H:%M:%S"),
                "device": str(device or core.CFG.get("phone_name") or "已配对手机")[:40],
                "requestId": str(request_id or "")[:80],
                "command": command_text[:240],
                "ok": bool(ok),
                "result": str(result or "")[:1000],
            })
            rows = rows[-300:]
            tmp = path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as stream:
                json.dump(rows, stream, ensure_ascii=False, indent=1)
            os.replace(tmp, path)
    except Exception as exc:
        core.log("device chat receipt write failed: %s" % exc)


def _lan_dedup_claim(request_id, digest):
    """原子占位，返回 (状态, 缓存条目)：claimed/replay/
    in_progress/conflict。同号不同内容冲突拒绝。"""
    if not request_id:
        return "claimed", None
    now = time.time()
    with _lan_dedup_lock:
        e = _lan_dedup.get(request_id)
        if e is not None:
            expired = now - e[4] > (180 if e[1] == "in_progress"
                                     else 600)
            if not expired:
                if e[0] != digest:
                    return "conflict", e
                return ("in_progress" if e[1] == "in_progress"
                        else "replay"), e
            del _lan_dedup[request_id]
        _lan_dedup[request_id] = [digest, "in_progress",
                                  False, "", now]
        while len(_lan_dedup) > 200:
            done_keys = [k for k, v in _lan_dedup.items()
                         if v[1] != "in_progress"]
            if not done_keys:
                break
            del _lan_dedup[done_keys[0]]
        return "claimed", None


def _lan_dedup_complete(request_id, digest, ok, result):
    if not request_id:
        return
    with _lan_dedup_lock:
        _lan_dedup[request_id] = [digest, "done", ok, result,
                                  time.time()]


def _lan_dedup_abandon(request_id, digest):
    if not request_id:
        return
    with _lan_dedup_lock:
        e = _lan_dedup.get(request_id)
        if e and e[1] == "in_progress" and e[0] == digest:
            del _lan_dedup[request_id]


def _lan_client_ok(addr):
    """只服务回环/私网/CGNAT(Tailscale 100.64/10) 来源：
    服务绑 0.0.0.0，公网网卡暴露时不靠连接码一层硬扛。"""
    try:
        segs = [int(s) for s in str(addr).split(".")]
    except ValueError:
        return False
    if len(segs) != 4 or any(s < 0 or s > 255 for s in segs):
        return False
    a, b = segs[0], segs[1]
    return (a in (10, 127) or (a == 172 and 16 <= b <= 31) or
            (a == 192 and b == 168) or (a == 169 and b == 254) or
            (a == 100 and 64 <= b <= 127))


# ---------- 局域网 HMAC 签名防重放（与手机 LanAuth.kt 同协议） ----------
# 新客户端只发签名不发连接码原文：密钥由连接码 PBKDF2-HMAC-SHA256
# 12 万轮派生（连接码熵低，裸 HMAC 抓一次就能离线爆破），签名覆盖
# 模式+方法+原始路径+时间戳+nonce+正文哈希，时间窗 ±5 分钟，
# nonce 窗内只许用一次，比较全走 hmac.compare_digest，响应也签名
# 防伪造回执。旧客户端明文连接码仍接受但明确降级：回包头
# X-AP2-Auth: legacy-plaintext 明标+记日志，不假装安全；签名与
# 明文混带、签名残缺一律拒绝。明文 HTTP 正文同网仍可见，签名
# 保真实性+防重放，不保保密性。
# 签名窗/轮数/头名与手机 LanAuth.kt 同协议，数值在 protocol.json
LAN_AUTH_WINDOW_MS = ap2_protocol.CONSTANTS["lan_auth_window_ms"]
LAN_AUTH_ITERATIONS = ap2_protocol.CONSTANTS["lan_auth_iterations"]
LAN_AUTH_HEADERS = tuple(ap2_protocol.CONSTANTS["lan_auth_headers"])
_lan_key_cache = {}
_lan_key_lock = threading.Lock()
_lan_nonce_seen = {}  # scope\nnonce -> 过期时刻(ms)
_lan_nonce_lock = threading.Lock()
_lan_legacy_log_at = [0.0]


def _lan_derive_key(secret, mode="pair"):
    cache_id = hashlib.sha256(
        (mode + "\n" + secret).encode()).hexdigest()
    with _lan_key_lock:
        key = _lan_key_cache.get(cache_id)
    if key is not None:
        return key
    key = hashlib.pbkdf2_hmac(
        "sha256", secret.encode(),
        ("AP2-LAN-v1\n" + mode).encode(),
        LAN_AUTH_ITERATIONS, 32)
    with _lan_key_lock:
        if len(_lan_key_cache) >= 32:
            _lan_key_cache.clear()
        _lan_key_cache[cache_id] = key
    return key


def _lan_canonical(mode, method, raw_path, ts_ms, nonce, body_sha256):
    return "\n".join(["AP2-LAN-v1", mode, method, raw_path,
                      str(ts_ms), nonce, body_sha256.lower()])


def _lan_sign(secret, method, raw_path, ts_ms, nonce, body_sha256,
              mode="pair"):
    return hmac.new(
        _lan_derive_key(secret, mode),
        _lan_canonical(mode, method, raw_path, ts_ms, nonce,
                       body_sha256).encode(),
        hashlib.sha256).hexdigest()


def _lan_sign_response(secret, method, raw_path, nonce, status,
                       body_sha256, mode="pair"):
    canon = "\n".join(["AP2-LAN-v1-resp", mode, method, raw_path,
                        nonce, str(status), body_sha256.lower()])
    return hmac.new(_lan_derive_key(secret, mode), canon.encode(),
                    hashlib.sha256).hexdigest()


def _lan_headers(secret, method, raw_path, body=b"", ts_ms=None,
                 nonce=None):
    """客户端签名头全套（自测/将来电脑主动连手机用），不含秘密原文。"""
    if ts_ms is None:
        ts_ms = int(time.time() * 1000)
    if nonce is None:
        nonce = secrets.token_hex(16)
    body_hash = hashlib.sha256(body).hexdigest()
    return {
        "X-AP2-Auth-Version": "1",
        "X-AP2-Auth-Mode": "pair",
        "X-AP2-Timestamp": str(ts_ms),
        "X-AP2-Nonce": nonce,
        "X-AP2-Body-SHA256": body_hash,
        "X-AP2-Signature": _lan_sign(secret, method, raw_path, ts_ms,
                                     nonce, body_hash),
    }


def _lan_nonce_record(scope, nonce, ts_ms, now_ms):
    """验签通过后才记：未授权请求占不了缓存也烧不掉真 nonce。
    满了先清过期、还满就拒（fail-closed）。"""
    with _lan_nonce_lock:
        for k in [k for k, v in _lan_nonce_seen.items() if now_ms > v]:
            del _lan_nonce_seen[k]
        key = scope + "\n" + nonce
        if key in _lan_nonce_seen or len(_lan_nonce_seen) >= 4096:
            return False
        _lan_nonce_seen[key] = ts_ms + LAN_AUTH_WINDOW_MS
    return True


def _lan_verify(secret, method, raw_path, headers, now_ms=None):
    """返回 (失败种类或 None, nonce)。失败种类：
    bad_format/stale/bad_signature/replay。"""
    if now_ms is None:
        now_ms = int(time.time() * 1000)
    version = headers.get("X-AP2-Auth-Version") or ""
    mode = headers.get("X-AP2-Auth-Mode") or ""
    ts_raw = headers.get("X-AP2-Timestamp") or ""
    nonce = headers.get("X-AP2-Nonce") or ""
    body_hash = headers.get("X-AP2-Body-SHA256") or ""
    signature = headers.get("X-AP2-Signature") or ""
    if (version != "1" or mode != "pair"
            or not re.fullmatch(r"[A-Z]{1,16}", method or "")
            or not (raw_path or "").startswith("/")
            or any(ord(c) <= 32 or ord(c) == 127
                   for c in (raw_path or ""))
            or not re.fullmatch(r"[0-9]{1,16}", ts_raw)
            or not re.fullmatch(r"[A-Za-z0-9_-]{16,64}", nonce)
            or not re.fullmatch(r"[0-9a-fA-F]{64}", body_hash)
            or not re.fullmatch(r"[0-9a-fA-F]{64}", signature)):
        return "bad_format", nonce
    ts_ms = int(ts_raw)
    if abs(now_ms - ts_ms) > LAN_AUTH_WINDOW_MS:
        return "stale", nonce
    expected = _lan_sign(secret, method, raw_path, ts_ms, nonce,
                         body_hash, mode)
    if not hmac.compare_digest(expected, signature.lower()):
        return "bad_signature", nonce
    if not _lan_nonce_record(mode, nonce, ts_ms, now_ms):
        return "replay", nonce
    return None, nonce


def _lan_note_fail():
    """连接码/签名猜错计数：5 分钟窗错 10 次锁 5 分钟。
    成功不清计数，防借真客户端成功清零续猜。"""
    now = time.time()
    with _lan_lock:
        if now - _lan_fails[2] > 300:
            _lan_fails[2] = now
            _lan_fails[0] = 0
        _lan_fails[0] += 1
        if _lan_fails[0] >= 10:
            _lan_fails[0] = 0
            _lan_fails[2] = 0.0
            _lan_fails[1] = now + 300


class LanServer(ThreadingHTTPServer):
    """有界并发：以前每连接一线程无上限，慢连接能把线程
    开爆。全局最多 8 个、单 IP 最多 4 个，超了直接关连接。"""
    daemon_threads = True
    _sem = threading.BoundedSemaphore(8)
    _per_ip = {}
    _per_ip_lock = threading.Lock()

    def process_request(self, request, client_address):
        ip = client_address[0]
        with self._per_ip_lock:
            if self._per_ip.get(ip, 0) >= 4:
                request.close()
                return
            self._per_ip[ip] = self._per_ip.get(ip, 0) + 1
        if not self._sem.acquire(blocking=False):
            with self._per_ip_lock:
                self._per_ip[ip] -= 1
            request.close()
            return
        try:
            super().process_request(request, client_address)
        except Exception:
            self._sem.release()
            with self._per_ip_lock:
                self._per_ip[ip] -= 1
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self._sem.release()
            with self._per_ip_lock:
                ip = client_address[0]
                self._per_ip[ip] = max(0, self._per_ip.get(ip, 1) - 1)


class LanHandler(BaseHTTPRequestHandler):
    timeout = 30  # 慢连接 30 秒无数据断开，不长期占线程

    def log_message(self, *a):
        pass

    def _headers_ok(self):
        # 重复关键头/分块传输一律拒：防请求走私式歧义解析
        if self.headers.get("Transfer-Encoding") is not None:
            return False
        for name in (("Content-Length", "X-AP2-Pair-Code")
                     + LAN_AUTH_HEADERS):
            if len(self.headers.get_all(name) or []) > 1:
                return False
        return True

    def _auth(self):
        """返回 (是否放行, HTTP 状态码, 失败文案)。
        签名优先；旧客户端明文连接码默认拒绝，配置打开
        allow_legacy_plaintext 才降级放行（回包明标+记日志）。放行后 self._auth_state/nonce/body_hash
        供响应签名与正文哈希核对用。"""
        self._auth_state = "none"
        self._auth_nonce = ""
        self._auth_body_hash = ""
        # 没设连接码（或太短）局域网直连直接关闭：以前空码全放行，
        # 同 WiFi 任何设备都能 POST /command 跑 shell
        code = str(core.CFG.get("pair_code") or "")
        if len(code) < 6:
            return False, 403, "局域网连接码不对"
        signed = any(self.headers.get(name) for name in LAN_AUTH_HEADERS)
        given = self.headers.get("X-AP2-Pair-Code") or ""
        if signed and given:
            return False, 400, "签名与明文令牌不能混用，未处理"
        now = time.time()
        with _lan_lock:
            if now < _lan_fails[1]:
                return False, 403, "局域网连接码不对"
        if signed:
            fail, nonce = _lan_verify(code, self.command, self.path,
                                      self.headers)
            if fail is None:
                self._auth_state = "hmac-v1"
                self._auth_nonce = nonce
                self._auth_body_hash = (
                    self.headers.get("X-AP2-Body-SHA256") or "").lower()
                return True, 200, ""
            if fail == "bad_signature":
                _lan_note_fail()
            return False, (400 if fail == "bad_format" else 401), {
                "bad_format": "签名头不全或格式不对，未处理",
                "stale": "签名已过期或两台设备时间差太多（±5分钟），"
                         "对时后重试，未处理",
                "replay": "这个请求已用过（防重放），未重复处理",
            }.get(fail, "局域网连接码不对")
        # 明文兼容默认关：配置 allow_legacy_plaintext=true 才接受
        # 旧客户端原文码；新手机全走签名，不需要开。
        if given and not core.CFG.get("allow_legacy_plaintext"):
            return False, 403, ("明文兼容未开启：请更新手机 AP2 到"
                                "签名版，或在电脑端配置里打开 "
                                "allow_legacy_plaintext 再连")
        # 旧客户端明文降级：成功不清失败计数（防借真客户端
        # 成功清零续猜），日志节流防轮询冲掉日志
        if given and hmac.compare_digest(given, code):
            self._auth_state = "legacy-plaintext"
            if now - _lan_legacy_log_at[0] >= 600:
                _lan_legacy_log_at[0] = now
                core.log("旧客户端明文连接码降级通道 %s（无签名防重放，"
                    "更新手机 AP2 后自动走 HMAC 签名）" % self.path)
            return True, 200, ""
        if given:
            _lan_note_fail()
        return False, 403, "局域网连接码不对"

    def _body_hash_ok(self, actual_hex):
        """签名请求正文实际哈希与声明值常量时间核对；
        明文降级无此校验（本来就没有签名覆盖）。"""
        if getattr(self, "_auth_state", "none") != "hmac-v1":
            return True
        return hmac.compare_digest(self._auth_body_hash, actual_hex)

    def _send(self, code, body, content_type=None, download_name=None):
        if isinstance(body, str):
            body = body.encode()
        self.send_response(code)
        self.send_header("X-AP2-PC-Version", core.PC_VERSION)
        if content_type:
            self.send_header("Content-Type", content_type)
        elif (urlparse(self.path).path == "/screen" and
                isinstance(body, bytes) and body.startswith(bytes((255, 216)))):
            self.send_header("Content-Type", "image/jpeg")
            self.send_header("Cache-Control", "no-store, no-cache, must-revalidate")
        elif isinstance(body, bytes) and body.lstrip().startswith(b"{"):
            self.send_header("Content-Type", "application/json; charset=utf-8")
        elif isinstance(body, bytes):
            self.send_header("Content-Type", "application/octet-stream")
        else:
            self.send_header("Content-Type", "text/plain; charset=utf-8")
        if download_name:
            from urllib.parse import quote
            safe_name = os.path.basename(str(download_name)).replace("\\", "_")
            self.send_header("Content-Disposition",
                "attachment; filename*=UTF-8''" + quote(safe_name, safe=""))
            self.send_header("Cache-Control", "no-store, no-cache, must-revalidate")
        state = getattr(self, "_auth_state", "none")
        self.send_header("X-AP2-Auth", state)
        if state == "hmac-v1":
            self.send_header(
                "X-AP2-Response-Signature",
                _lan_sign_response(
                    str(core.CFG.get("pair_code") or ""), self.command,
                    self.path, self._auth_nonce, code,
                    hashlib.sha256(body).hexdigest()))
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        path = urlparse(self.path).path
        if not _lan_client_ok(self.client_address[0]):
            self._send(403, "只接受局域网连接")
            return
        if not self._headers_ok():
            self._send(400, "请求头不对，未处理")
            return
        ok, code, msg = self._auth()
        if not ok:
            self._send(code, msg)
            return
        # 签名 GET 正文必须为空：声明哈希不是空哈希说明签名
        # 覆盖的正文没发/被换，明拒不猜
        if not self._body_hash_ok(hashlib.sha256(b"").hexdigest()):
            self._send(400, "签名与正文对不上，未处理")
        elif path == "/ping":
            self._send(200, "电脑在线：" + platform.node())
        elif path == "/capabilities":
            self._send(200, core.execute("capabilities", "")[1])
        elif path == "/download":
            # 文件走独立二进制通道，不再把 Base64 塞进有长度上限的命令回执。
            # 查询参数属于原始签名路径，文件名/路径被篡改会验签失败。
            requested = parse_qs(urlparse(self.path).query,
                                 keep_blank_values=True).get("path", [""])[0]
            if not requested or len(requested) > 4096:
                self._send(400, "缺少有效文件路径")
                return
            file_path = os.path.realpath(os.path.expanduser(requested))
            if not os.path.isfile(file_path):
                self._send(404, "文件不存在或不是普通文件")
                return
            try:
                size = os.path.getsize(file_path)
                limit = int(core.FILE_GET_MAX)
                if size > limit:
                    self._send(413, "文件太大（上限 %s）" %
                               core.human_size(limit))
                    return
                with open(file_path, "rb") as source:
                    payload = source.read(limit + 1)
                if len(payload) != size or len(payload) > limit:
                    self._send(409, "文件读取期间发生变化，未发送不完整文件")
                    return
                mime = mimetypes.guess_type(file_path)[0] or \
                    "application/octet-stream"
                self._send(200, payload, content_type=mime,
                           download_name=os.path.basename(file_path))
            except OSError as exc:
                self._send(500, "读取文件失败：" + str(exc)[:160])
        elif path == "/screen":
            # 由电脑端用户明确授权；记录最近请求时间，界面显示手机正在查看。
            if not core.CFG.get("allow_screen_view", True):
                self._send(403, "电脑端已关闭屏幕共享")
                return
            core.REMOTE_STATUS["screen_last_request"] = time.time()
            # 独立于命令队列的桌面预览：按需采集，不落盘；响应由 _send 做 HMAC 签名。
            try:
                from io import BytesIO
                image, _capture_backend = ap2_screen_capture.capture_desktop()
                image.thumbnail((1600, 1200))
                buf = BytesIO()
                image.save(buf, format="JPEG", quality=68, optimize=True)
                payload = buf.getvalue()
                if len(payload) > 2 * 1024 * 1024:
                    image.thumbnail((1280, 960))
                    buf = BytesIO()
                    image.save(buf, format="JPEG", quality=55, optimize=True)
                    payload = buf.getvalue()
                if not payload or len(payload) > 2 * 1024 * 1024:
                    self._send(413, "屏幕画面过大，已拒绝发送")
                else:
                    self._send(200, payload)
            except ImportError:
                self._send(503, "电脑端缺少 Pillow，无法采集桌面")
            except Exception as exc:
                self._send(503, "桌面采集失败（确认电脑有活动桌面）：" + str(exc)[:160])
        elif path == "/screen/meta":
            if not core.CFG.get("allow_screen_view", True):
                self._send(403, "电脑端已关闭屏幕共享")
                return
            try:
                image, _capture_backend = ap2_screen_capture.capture_desktop()
                w, h = image.size
            except ImportError:
                self._send(503, "电脑端缺少 Pillow，无法读取桌面分辨率")
                return
            except Exception as exc:
                self._send(503, "桌面分辨率读取失败：" + str(exc)[:160])
                return
            meta = json.dumps({
                "ok": True,
                "width": int(w),
                "height": int(h),
                "allow_screen_view": bool(core.CFG.get("allow_screen_view", True)),
                "allow_phone_control": bool(core.CFG.get("allow_phone_control", True)),
                "host": platform.node(),
                "capture_backend": _capture_backend,
            }, ensure_ascii=False).encode("utf-8")
            self._send(200, meta, content_type="application/json; charset=utf-8")
        elif path == "/screen/stream":
            if not core.CFG.get("allow_screen_view", True):
                self._send(403, "电脑端已关闭屏幕共享")
                return
            qs = parse_qs(urlparse(self.path).query)
            try:
                fps = max(1, min(24, int(qs.get("fps", ["10"])[0])))
                quality = max(25, min(90, int(qs.get("q", ["55"])[0])))
                max_w = max(480, min(1920, int(qs.get("w", ["1280"])[0])))
            except Exception:
                fps, quality, max_w = 10, 55, 1280
            interval = 1.0 / float(fps)
            try:
                from io import BytesIO
                # Capture backend tries MSS first (independent of Pillow's
                # ImageGrab path), then falls back to Pillow for compatibility.
            except ImportError:
                self._send(503, "电脑端缺少 Pillow，无法推送桌面视频流")
                return
            self.send_response(200)
            self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=ap2frame")
            self.send_header("Cache-Control", "no-store, no-cache, must-revalidate")
            self.send_header("Pragma", "no-cache")
            self.send_header("Connection", "close")
            self.end_headers()
            try:
                capture_failures = 0
                while core.CFG.get("allow_screen_view", True):
                    t0 = time.time()
                    core.REMOTE_STATUS["screen_last_request"] = t0
                    try:
                        img, _capture_backend = ap2_screen_capture.capture_desktop()
                        capture_failures = 0
                    except (BrokenPipeError, ConnectionResetError):
                        raise
                    except Exception as capture_error:
                        # Keep the authenticated stream alive during display power
                        # transitions or temporary capture backend failures. Never
                        # send a cached/stale frame as if it were live.
                        capture_failures += 1
                        if capture_failures in (1, 5, 20) or capture_failures % 60 == 0:
                            core.log("screen capture temporarily unavailable (#%d): %s" %
                                     (capture_failures, str(capture_error)[:180]))
                        time.sleep(min(2.0, interval * min(capture_failures, 10)))
                        continue
                    if img.width > max_w:
                        new_h = max(1, int(round(img.height * (max_w / float(img.width)))))
                        img = img.resize((max_w, new_h))
                    buf = BytesIO()
                    img.save(buf, format="JPEG", quality=quality)
                    frame = buf.getvalue()
                    part = (
                        b"--ap2frame\r\n"
                        b"Content-Type: image/jpeg\r\n"
                        b"Content-Length: " + str(len(frame)).encode("ascii") + b"\r\n\r\n"
                        + frame + b"\r\n"
                    )
                    self.wfile.write(part)
                    self.wfile.flush()
                    remain = interval - (time.time() - t0)
                    if remain > 0:
                        time.sleep(remain)
            except (BrokenPipeError, ConnectionResetError, OSError) as stream_error:
                # Client closed the stream or the socket became unavailable.
                core.REMOTE_STATUS["screen_stream_connected"] = False
                if not isinstance(stream_error, (BrokenPipeError, ConnectionResetError)):
                    core.log("screen stream socket error: %s" % str(stream_error)[:180])
            except Exception as stream_error:
                # Do not silently hide encoder/runtime faults; record the cause
                # so a frozen remote preview can be diagnosed from PC logs.
                core.REMOTE_STATUS["screen_stream_connected"] = False
                core.log("screen stream stopped unexpectedly: %s" % str(stream_error)[:240])
        else:
            self._send(404, "没有这个地址")

    def do_POST(self):
        path = urlparse(self.path).path
        if not _lan_client_ok(self.client_address[0]):
            self._send(403, "只接受局域网连接")
            return
        if not self._headers_ok():
            self._send(400, "请求头不对，未处理")
            return
        ok, code, msg = self._auth()
        if not ok:
            self._send(code, msg)
            return
        cl_raw = (self.headers.get("Content-Length") or "0").strip()
        if not re.fullmatch(r"[0-9]{1,10}", cl_raw):
            self._send(400, "内容长度不对")
            return
        length = int(cl_raw)
        limit = LAN_UPLOAD_MAX if path == "/upload" else LAN_COMMAND_MAX
        if length > limit:
            self._send(413, "内容太大（上限 %s）" % core.human_size(limit))
            return
        try:
            if path == "/upload":
                # 流式落临时文件，收完整才原子改名；配额先预留
                name = parse_qs(urlparse(self.path).query).get(
                    "filename", ["ap2-file"])[0]
                name = os.path.basename(name) or "ap2-file"
                name = re.sub(r"[\x00-\x1f]", "_", name).strip(" .") \
                    or "ap2-file"
                dest_dir = core.recv_dir()
                with _lan_lock:
                    used = sum(
                        os.path.getsize(os.path.join(dest_dir, f))
                        for f in os.listdir(dest_dir)
                        if os.path.isfile(os.path.join(dest_dir, f)))
                    if used + _lan_upload_reserved[0] + length > \
                            LAN_RECV_QUOTA:
                        self._send(413, "接收目录已满（配额 500MB），"
                                   "先清理旧文件")
                        return
                    _lan_upload_reserved[0] += length
                tmp = os.path.join(dest_dir, ".upload-%s.tmp"
                                   % secrets.token_hex(8))
                dest = None
                placeholder_created = False
                written = 0
                digest = hashlib.sha256()
                try:
                    with open(tmp, "wb") as f:
                        while written < length:
                            chunk = self.rfile.read(
                                min(1024 * 256, length - written))
                            if not chunk:
                                break
                            digest.update(chunk)
                            f.write(chunk)
                            written += len(chunk)
                    if written != length:
                        os.remove(tmp)
                        self._send(400, "内容没传完整，未保存")
                        return
                    # 签名覆盖正文哈希：实发与声明对不上整文件作废
                    if not self._body_hash_ok(digest.hexdigest()):
                        os.remove(tmp)
                        self._send(400, "签名与正文对不上，未保存")
                        return
                    with _lan_lock:
                        dest = core.unique_path(os.path.join(dest_dir, name))
                        # 原子占名后替换，避免并发同名互相覆盖
                        fd = os.open(dest, os.O_CREAT | os.O_EXCL
                                     | os.O_WRONLY)
                        os.close(fd)
                        placeholder_created = True
                        os.replace(tmp, dest)
                        placeholder_created = False
                    self._send(200, "已收到 %s（%s）" % (
                        os.path.basename(dest), core.human_size(written)))
                    return
                finally:
                    with _lan_lock:
                        _lan_upload_reserved[0] = max(
                            0, _lan_upload_reserved[0] - length)
                    if os.path.exists(tmp):
                        try:
                            os.remove(tmp)
                        except OSError:
                            pass
                    # If atomic replacement failed after reserving the final
                    # name, remove only our own empty placeholder; never leave
                    # a zero-byte file that looks like a completed upload.
                    if placeholder_created and dest and os.path.exists(dest):
                        try:
                            if os.path.getsize(dest) == 0:
                                os.remove(dest)
                        except OSError:
                            pass
            raw = self.rfile.read(length) if length > 0 else b""
            if len(raw) != length:
                self._send(400, "内容没传完整，未执行")
                return
            if not self._body_hash_ok(hashlib.sha256(raw).hexdigest()):
                self._send(400, "签名与正文对不上，未执行")
                return
            if path == "/input":
                if not core.CFG.get("allow_phone_control", True):
                    _record_device_chat("输入操控请求", "", False,
                                        "电脑端已关闭手机远程控制")
                    self._send(403, "电脑端已关闭远程控制")
                    return
                try:
                    event = json.loads(raw or b"{}")
                except Exception:
                    self._send(400, "输入事件格式不对（要 JSON）")
                    return
                try:
                    import ap2_remote_desktop
                    if event.get("width") and event.get("height"):
                        dw, dh = int(event["width"]), int(event["height"])
                    else:
                        # Match the coordinate space of /screen and /screen/stream.
                        desktop_image, _capture_backend = ap2_screen_capture.capture_desktop()
                        dw, dh = desktop_image.size
                    kind, text = ap2_remote_desktop.format_input_command(event, dw, dh)
                except ImportError:
                    self._send(503, "电脑端缺少 Pillow，无法获取桌面坐标基准")
                    return
                except Exception as exc:
                    self._send(400, "输入事件无效：" + str(exc)[:160])
                    return
                ok, result = core.execute(kind, text, False)
                _record_device_chat(
                    kind + " · " + text,
                    str(event.get("requestId") or ""),
                    ok, result)
                payload = json.dumps({"ok": ok, "kind": kind, "result": str(result)[:400]},
                                     ensure_ascii=False).encode("utf-8")
                self._send(200 if ok else 400, payload,
                           content_type="application/json; charset=utf-8")
                return
            if path == "/command":
                if not core.CFG.get("allow_phone_control", True):
                    try:
                        denied = json.loads(raw or b"{}")
                    except Exception:
                        denied = {}
                    _record_device_chat(
                        str(denied.get("kind", "设备指令")) + " · " +
                        str(denied.get("text", "")),
                        str(denied.get("requestId") or ""),
                        False, "电脑端已关闭手机远程控制")
                    self._send(403, "电脑端已关闭手机远程控制")
                    return
                try:
                    o = json.loads(raw or b"{}")
                except Exception:
                    self._send(400, "命令格式不对（要 JSON）")
                    return
                kind = str(o.get("kind", "shell"))
                text = str(o.get("text", ""))
                confirmed = bool(o.get("confirmed"))
                request_id = str(o.get("requestId") or "")
                if not re.fullmatch(r"[A-Za-z0-9._-]{8,80}",
                                    request_id):
                    request_id = ""
                digest = hashlib.sha256(
                    (kind + "\n" + text + "\n" +
                     str(confirmed)).encode()).hexdigest()
                claim, cached = _lan_dedup_claim(request_id, digest)
                if claim == "replay":
                    ok, result = cached[2], cached[3]
                elif claim == "in_progress":
                    self._send(409, json.dumps(
                        {"ok": False,
                         "result": "同一请求正在处理，未重复执行；"
                                   "稍后用同请求号重试看结果",
                         "requestId": request_id},
                        ensure_ascii=False))
                    return
                elif claim == "conflict":
                    self._send(409, json.dumps(
                        {"ok": False,
                         "result": "请求号已用于不同命令，未执行；"
                                   "换个请求号",
                         "requestId": request_id},
                        ensure_ascii=False))
                    return
                else:
                    try:
                        if kind == "agent-chat":
                            # Route natural language through the PC AP model/tool agent.
                            # Lazy import avoids the ap2_gui <-> ap2_transport startup cycle.
                            from ap2_gui import execute_device_chat
                            ok, result = execute_device_chat(
                                text, request_id=request_id)
                        else:
                            ok, result = core.execute(kind, text, confirmed)
                    except Exception:
                        _lan_dedup_abandon(request_id, digest)
                        raise
                    _lan_dedup_complete(request_id, digest, ok, result)
                if claim != "replay":
                    _record_device_chat(kind + " · " + text, request_id, ok, result)
                # 结构化回执 {ok,result}：手机以 ok 字段为准，
                # 不拿 HTTP 状态码猜成功（状态码保留兼容旧版）
                self._send(200 if ok else 500, json.dumps(
                    {"ok": ok, "result": result,
                     "requestId": request_id}, ensure_ascii=False))
            else:
                self._send(404, "没有这个地址")
        except Exception as e:
            core.log("lan error: %s" % e)
            try:
                self._send(500, "电脑端出错：" + str(e))
            except Exception:
                pass


def lan_ips():
    """本机局域网 IPv4 列表（私网优先）。"""
    ips = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None,
                                       socket.AF_INET):
            ip = info[4][0]
            if ip not in ips and not ip.startswith("127."):
                ips.append(ip)
    except Exception:
        pass
    if not ips:
        try:
            sk = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sk.connect(("8.8.8.8", 80))
            ips.append(sk.getsockname()[0])
            sk.close()
        except Exception:
            pass
    return ips


def show_lan_qr(ip, pair_code):
    """生成局域网配对二维码（手机扫码解析 kind=pc 已现成）。"""
    payload = json.dumps({"app": "AP2", "kind": "pc",
                          "address": "%s:%d" % (ip, core.LAN_PORT), "code": pair_code})
    try:
        import qrcode
        path = os.path.join(core.DATA_DIR, "局域网配对二维码.png")
        qrcode.make(payload).save(path)
        print("局域网二维码已生成：%s（AP2 设备空间扫码连接）" % path)
        try:
            if core.IS_WIN:
                os.startfile(path)
        except Exception:
            pass
    except ImportError:
        print("没装 qrcode 库，在 AP2 里手填地址 %s:%d 和连接码"
              % (ip, core.LAN_PORT))



_lock_fh = None


def acquire_single_instance():
    """单实例锁：第二个进程明说已在运行并退出，防命令执行两遍。"""
    global _lock_fh
    path = os.path.join(core.DATA_DIR, "ap2_pc.lock")
    try:
        _lock_fh = open(path, "a+")
        if core.IS_WIN:
            import msvcrt
            msvcrt.locking(_lock_fh.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(_lock_fh, fcntl.LOCK_EX | fcntl.LOCK_NB)
        return True
    except Exception:
        return False


