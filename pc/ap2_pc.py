#!/usr/bin/env python3
# AP2 电脑端：常驻轮询云端加密队列，AP2 在外也能操控家里电脑。
# 不用 VPN、不用端口映射。速度分级：局域网直连 > 点对点打洞 > 云端中转。
# 首次运行按提示配对（粘贴 AP2 复制的配对信息，或本机生成二维码给 AP2 扫）。
import base64, hashlib, hmac, json, os, platform, secrets, socket
import subprocess, sys, threading, time, urllib.request, urllib.error
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

try:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
except ImportError:
    print("缺 cryptography 库，先运行：pip install cryptography")
    sys.exit(1)

HERE = os.path.dirname(os.path.abspath(__file__))
CONFIG = os.path.join(HERE, "ap2_pc_config.json")
DANGEROUS = ["del ", "rm ", "rmdir", "format", "shutdown", "restart",
             "reg delete", "net user", "taskkill", "remove-item",
             "删除", "关机", "重启"]


def load_config():
    if os.path.exists(CONFIG):
        with open(CONFIG, encoding="utf-8") as f:
            cfg = json.load(f)
        # 中转统一 GitHub：旧配置里的其它 provider 直接忽略
        cfg["provider"] = "github"
        return cfg
    print("首次配对，两种方式选一：")
    print("1 粘贴 AP2 设备空间复制的电脑配对信息（JSON）")
    print("2 本机生成配对二维码，AP2 扫码（需先填 GitHub 中转仓库）")
    choice = input("选 1 或 2：").strip()
    cfg = {}
    if choice == "1":
        raw = input("粘贴配对 JSON：").strip()
        o = json.loads(raw)
        # 旧配对信息里的 provider 直接忽略，中转统一 GitHub
        cfg = {"provider": "github",
               "repo": o.get("repo", ""), "secret": o["secret"]}
    else:
        cfg["provider"] = "github"
        cfg["repo"] = input("GitHub 中转仓库（用户名/仓库名，私有仓库）：").strip()
        cfg["secret"] = base64.urlsafe_b64encode(
            secrets.token_bytes(24)).decode().rstrip("=")
        payload = json.dumps({"app": "AP2", "kind": "pc-relay",
                              "provider": cfg["provider"],
                              "repo": cfg.get("repo", ""),
                              "secret": cfg["secret"]})
        with open(os.path.join(HERE, "配对信息.txt"), "w",
                  encoding="utf-8") as f:
            f.write(payload)
        try:
            import qrcode
            qrcode.make(payload).save(os.path.join(HERE, "配对二维码.png"))
            print("已生成 配对二维码.png，用 AP2 设备空间扫码配对")
        except ImportError:
            print("没装 qrcode 库，配对信息在 配对信息.txt")
    if "/" not in cfg.get("repo", ""):
        user = input("GitHub 用户名：").strip()
        cfg["repo"] = user + "/" + cfg.get("repo", "")
    cfg["account"] = cfg["repo"].split("/")[0]
    cfg["token"] = input("GitHub 令牌（只存本机）：").strip()
    cfg["pair_code"] = input("局域网连接码（可空，AP2 填同一个）：").strip()
    with open(CONFIG, "w", encoding="utf-8") as f:
        json.dump(cfg, f, ensure_ascii=False)
    print("配对完成，配置已存本机 ap2_pc_config.json")
    return cfg


CFG = load_config()
SECRET = CFG["secret"]
QUEUE_FILE = "ap2-pc-queue.enc"


def encrypt(plain):
    salt, iv = os.urandom(16), os.urandom(12)
    key = hashlib.pbkdf2_hmac("sha256", SECRET.encode(), salt, 120000, 32)
    ct = AESGCM(key).encrypt(iv, plain.encode(), None)
    return json.dumps({"v": 1, "app": "AP2-Muse",
                       "salt": base64.b64encode(salt).decode(),
                       "iv": base64.b64encode(iv).decode(),
                       "data": base64.b64encode(ct).decode()})


def decrypt(envelope):
    o = json.loads(envelope)
    key = hashlib.pbkdf2_hmac("sha256", SECRET.encode(),
                              base64.b64decode(o["salt"]), 120000, 32)
    return AESGCM(key).decrypt(base64.b64decode(o["iv"]),
                               base64.b64decode(o["data"]), None).decode()


def http(method, url, body=None, headers=None):
    req = urllib.request.Request(url, data=body, method=method,
                                 headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode(errors="ignore")


def fetch_queue():
    url = ("https://api.github.com/repos/%s/contents/%s"
           % (CFG["repo"], QUEUE_FILE))
    code, text = http("GET", url, headers={
        "Authorization": "Bearer " + CFG["token"],
        "Accept": "application/vnd.github+json"})
    if code == 404:
        return [], None
    if code != 200:
        raise RuntimeError("GitHub 读取失败 %s" % code)
    o = json.loads(text)
    raw = base64.b64decode(o["content"]).decode()
    return json.loads(decrypt(raw)), o["sha"]


def push_queue(queue, sha):
    body = encrypt(json.dumps(queue, ensure_ascii=False))
    payload = {"message": "AP2 pc queue",
               "content": base64.b64encode(body.encode()).decode()}
    if sha:
        payload["sha"] = sha
    code, _ = http("PUT",
                   "https://api.github.com/repos/%s/contents/%s"
                   % (CFG["repo"], QUEUE_FILE),
                   json.dumps(payload).encode(),
                   {"Authorization": "Bearer " + CFG["token"],
                    "Accept": "application/vnd.github+json",
                    "Content-Type": "application/json"})
    if code not in (200, 201):
        raise RuntimeError("GitHub 上传失败 %s" % code)


def merge(local, remote):
    by_id = {}
    for item in remote + local:
        i = item.get("id")
        if not i:
            continue
        old = by_id.get(i)
        score = lambda o: (2 if o.get("result") else 0) + (
            1 if o.get("status") in ("已回传", "已执行", "执行失败") else 0)
        if old is None or score(item) > score(old) or (
                score(item) == score(old)
                and item.get("at", 0) >= old.get("at", 0)):
            by_id[i] = item
    return sorted(by_id.values(), key=lambda o: o.get("at", 0))[-100:]


def execute(kind, text, confirmed):
    if kind == "ping":
        return True, "电脑在线：" + platform.node()
    if kind == "status":
        return True, "%s %s，用户目录 %s" % (
            platform.node(), platform.platform(), os.path.expanduser("~"))
    if kind == "list":
        path = text.strip() or os.path.expanduser("~")
        try:
            names = sorted(os.listdir(path))[:200]
            return True, path + "\n" + "\n".join(names)
        except Exception as e:
            return False, "列不了文件：" + str(e)
    if kind == "file-get":
        path = text.strip()
        try:
            if os.path.getsize(path) > 200_000:
                return False, "文件太大（超过 200KB），远程只传小文件"
            with open(path, "rb") as f:
                return True, base64.b64encode(f.read()).decode()
        except Exception as e:
            return False, "读不了文件：" + str(e)
    if kind == "open":
        target = text.strip()
        if not target:
            return False, "说清打开什么（文件/文件夹/网址/程序）"
        try:
            if target.startswith(("http://", "https://")):
                import webbrowser; webbrowser.open(target)
            elif os.name == "nt":
                os.startfile(target)
            else:
                subprocess.Popen(["xdg-open", target])
            return True, "电脑已打开：" + target
        except Exception as e:
            return False, "打开失败：" + str(e)
    if kind == "clipboard-get":
        try:
            if os.name == "nt":
                r = subprocess.run(["powershell", "-NoProfile", "-Command",
                                    "Get-Clipboard"], capture_output=True,
                                   text=True, timeout=15)
                return True, (r.stdout.strip() or "电脑剪贴板是空的")[:4000]
            return False, "这台电脑系统不支持读剪贴板"
        except Exception as e:
            return False, "读剪贴板失败：" + str(e)
    if kind == "clipboard-set":
        try:
            if os.name == "nt":
                subprocess.run(["powershell", "-NoProfile", "-Command",
                                "Set-Clipboard -Value $input"],
                               input=text, text=True, timeout=15, check=True)
                return True, "已写入电脑剪贴板"
            return False, "这台电脑系统不支持写剪贴板"
        except Exception as e:
            return False, "写剪贴板失败：" + str(e)
    if kind == "processes":
        try:
            cmd = (["tasklist"] if os.name == "nt" else ["ps", "aux"])
            r = subprocess.run(cmd, capture_output=True, text=True, timeout=20)
            lines = r.stdout.splitlines()
            return True, "\n".join(lines[:60])[:6000]
        except Exception as e:
            return False, "看不了进程：" + str(e)
    if kind == "screenshot":
        try:
            from PIL import ImageGrab
            dest = os.path.join(os.path.expanduser("~"), "AP2接收")
            os.makedirs(dest, exist_ok=True)
            path = os.path.join(dest, "电脑截屏-%s.jpg" %
                                time.strftime("%m%d-%H%M%S"))
            img = ImageGrab.grab().convert("RGB")
            img.thumbnail((1280, 1280))
            img.save(path, quality=70)
            return True, "电脑截屏已存：" + path + "（%dKB）" % (
                os.path.getsize(path) // 1024)
        except ImportError:
            return False, "电脑没装 Pillow，截不了屏：pip install Pillow"
        except Exception as e:
            return False, "截屏失败：" + str(e)
    if kind == "download":
        url = text.strip()
        if not url.startswith(("http://", "https://")):
            return False, "给电脑一个 http/https 下载地址"
        try:
            dest = os.path.join(os.path.expanduser("~"), "AP2接收")
            os.makedirs(dest, exist_ok=True)
            name = os.path.basename(urlparse(url).path) or "ap2-download"
            path = os.path.join(dest, name)
            urllib.request.urlretrieve(url, path)
            return True, "电脑已下载到 " + path + "（%dKB）" % (
                os.path.getsize(path) // 1024)
        except Exception as e:
            return False, "电脑下载失败：" + str(e)
    if kind == "file-put":
        # text = 文件名|base64（小文件）
        try:
            name, b64 = text.split("|", 1)
            data = base64.b64decode(b64)
            if len(data) > 2_000_000:
                return False, "文件太大，远程只传 2MB 内小文件"
            dest = os.path.join(os.path.expanduser("~"), "AP2接收")
            os.makedirs(dest, exist_ok=True)
            path = os.path.join(dest, os.path.basename(name))
            with open(path, "wb") as f:
                f.write(data)
            return True, "电脑已收到 " + path
        except Exception as e:
            return False, "传文件到电脑失败：" + str(e)
    if kind in ("lock", "sleep"):
        if not confirmed:
            return False, "锁屏/睡眠未在 AP2 确认，已拒绝"
        try:
            if os.name == "nt":
                cmd = ("rundll32.exe user32.dll,LockWorkStation"
                       if kind == "lock" else
                       "rundll32.exe powrprof.dll,SetSuspendState 0,1,0")
                subprocess.Popen(cmd, shell=True)
                return True, "电脑已" + ("锁屏" if kind == "lock" else "睡眠")
            return False, "这台电脑系统不支持远程锁屏/睡眠"
        except Exception as e:
            return False, "执行失败：" + str(e)
    if kind == "shell":
        if any(d in text.lower() for d in DANGEROUS) and not confirmed:
            return False, "危险命令未在 AP2 确认，已拒绝执行"
        try:
            r = subprocess.run(text, shell=True, timeout=60,
                               capture_output=True, text=True,
                               cwd=os.path.expanduser("~"))
            out = (r.stdout + r.stderr).strip()[:8000]
            return r.returncode == 0, out or ("退出码 %s" % r.returncode)
        except subprocess.TimeoutExpired:
            return False, "命令超时（60 秒）已停止"
        except Exception as e:
            return False, "执行失败：" + str(e)
    return False, "不认识的命令类型：" + kind


def hmac_b64(data):
    raw = hmac.new(SECRET.encode(), data.encode(), hashlib.sha256).digest()
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


# ---------- 点对点打洞：STUN 找公网地址 + UDP 服务 ----------
UDP = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
UDP.bind(("0.0.0.0", 0))


def stun_endpoint():
    tx = secrets.token_bytes(12)
    req = b"\x00\x01\x00\x00\x21\x12\xa4\x42" + tx
    UDP.settimeout(3)
    UDP.sendto(req, ("stun.l.google.com", 19302))
    data, _ = UDP.recvfrom(512)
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


def udp_server():
    while True:
        try:
            UDP.settimeout(None)
            data, addr = UDP.recvfrom(65535)
            text = data.decode(errors="ignore")
            if text.startswith("AP2PING "):
                parts = text.split(" ")
                if len(parts) == 3 and parts[2] == hmac_b64(parts[1]):
                    UDP.sendto(("AP2PONG %s %s" % (
                        parts[1], hmac_b64(parts[1] + "pong"))).encode(),
                        addr)
                continue
            o = json.loads(text)
            nonce, kind, cmd = o["nonce"], o["kind"], o["text"]
            if o.get("auth") != hmac_b64(nonce + kind + cmd):
                continue
            ok, result = execute(kind, cmd, bool(o.get("confirmed")))
            result = result[:60000]
            UDP.sendto(json.dumps({
                "ok": ok, "result": result,
                "auth": hmac_b64(nonce + result)}).encode(), addr)
        except Exception:
            pass


# ---------- 局域网直连：HTTP 服务 ----------
class LanHandler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _auth_ok(self):
        code = CFG.get("pair_code", "")
        return not code or self.headers.get("X-AP2-Pair-Code") == code

    def do_GET(self):
        if urlparse(self.path).path == "/ping" and self._auth_ok():
            body = ("电脑在线：" + platform.node()).encode()
            self.send_response(200)
            self.end_headers()
            self.wfile.write(body)
        else:
            self.send_response(403)
            self.end_headers()

    def do_POST(self):
        path = urlparse(self.path).path
        if not self._auth_ok():
            self.send_response(403)
            self.end_headers()
            return
        length = int(self.headers.get("Content-Length", 0))
        raw = self.rfile.read(length)
        if path == "/command":
            o = json.loads(raw or b"{}")
            ok, result = execute(o.get("kind", "shell"),
                                 o.get("text", ""),
                                 bool(o.get("confirmed")))
            self.send_response(200 if ok else 500)
            self.end_headers()
            self.wfile.write(result.encode())
        elif path == "/upload":
            name = parse_qs(urlparse(self.path).query).get(
                "filename", ["ap2-file"])[0]
            name = os.path.basename(name)
            dest = os.path.join(os.path.expanduser("~"), "AP2接收")
            os.makedirs(dest, exist_ok=True)
            with open(os.path.join(dest, name), "wb") as f:
                f.write(raw)
            self.send_response(200)
            self.end_headers()
            self.wfile.write(("已收到 " + name).encode())
        else:
            self.send_response(404)
            self.end_headers()


def main():
    threading.Thread(target=udp_server, daemon=True).start()
    try:
        lan = ThreadingHTTPServer(("0.0.0.0", 8765), LanHandler)
        threading.Thread(target=lan.serve_forever, daemon=True).start()
        print("局域网直连已开：本机地址:8765（AP2 扫码或手填）")
    except Exception as e:
        print("局域网服务没开起来（不影响云端远程）：", e)
    print("AP2 电脑端运行中，出门在外也能远程操控。关窗口即停止。")
    done = set()
    while True:
        try:
            queue, sha = fetch_queue()
            changed = False
            now = int(time.time() * 1000)
            hb = {"id": "pc-heartbeat", "type": "heartbeat",
                  "result": platform.node(), "status": "已回传", "at": now}
            queue = merge(queue, [hb])
            changed = True
            for item in queue:
                if item.get("type") != "pc" or item.get("id") in done:
                    continue
                if item.get("status") != "待电脑处理":
                    done.add(item.get("id"))
                    continue
                kind, text = item.get("kind", ""), item.get("text", "")
                if kind == "p2p-offer":
                    try:
                        mine = stun_endpoint()
                    except Exception:
                        mine = ""
                    if mine:
                        queue = merge(queue, [{
                            "id": "p2p-answer", "type": "p2p",
                            "text": mine, "at": int(time.time() * 1000)}])
                        host, port = text.rsplit(":", 1)
                        for _ in range(5):  # 同时打洞
                            UDP.sendto(b"AP2PUNCH",
                                       (host, int(port)))
                            time.sleep(0.3)
                    item["status"] = "已执行"
                    item["result"] = "已回公网地址" if mine else "打洞失败走云端"
                else:
                    ok, result = execute(kind, text,
                                         bool(item.get("confirmed")))
                    item["status"] = "已执行" if ok else "执行失败"
                    item["result"] = result[:8000]
                    print("执行", kind, text[:60], "->", item["status"])
                done.add(item.get("id"))
                changed = True
            if changed:
                push_queue(queue, sha)
        except Exception as e:
            print("同步失败，稍后重试：", e)
        time.sleep(5)


if __name__ == "__main__":
    main()
