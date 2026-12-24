#!/usr/bin/env python3
"""Muse 直接操控 AP：结构化指令发送端。

往加密中转队列（ap2-muse-queue.enc，与 AP 同一信封格式）发
type=ap-command 指令，AP 轮询到直接执行工具（不经 AP 本机模型），
回执写回同一条任务；本脚本等回执并打印，办没办成看回执不靠猜。

用法：
  ap_command.py send <工具英文名> '<参数JSON>' [--wait 秒]
  ap_command.py batch '<JSON数组:[{"tool":..,"args":{..}},..]>' [--wait 秒]
  ap_command.py wait <指令id> [--wait 秒]
  ap_command.py list

配对信息读 ~/.config/ap2-relay/pairing.json（secret+repo），
密钥只在本机用，不打印、不进指令。协议见 docs/muse-ap-command.md。
"""
import argparse
import base64
import hashlib
import hmac
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import http.client
import urllib.error
import urllib.request
import uuid

try:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
except ModuleNotFoundError:
    # 系统 python 没加密库时切到中转 venv 重跑自己，不让用户装包
    _venv = os.path.expanduser("~/.config/ap2-relay/venv/bin/python")
    if os.path.exists(_venv) and sys.executable != _venv:
        os.execv(_venv, [_venv] + sys.argv)
    raise

# Muse 侧出站策略已实测拦截 ntfy（403），唤醒默认关，避免同步
# 白等；以后真有可达通道，AP2_WAKE=1 打开（发布仍走后台线程）。
ENABLE_WAKE = os.environ.get("AP2_WAKE", "0") == "1"
QUEUE_FILE = "ap2-muse-queue.enc"
TERMINAL = ("已执行", "执行失败", "需确认", "已拒绝", "已过期")
PAIRING = os.path.expanduser("~/.config/ap2-relay/pairing.json")
GITHUB = "/opt/hatch/bin/github"
# 本地队列缓存：send 时 10 分钟内免拉取直接合并推送，省一轮
# 子进程（直连 GitHub 接口需令牌，配对信息无令牌、不可提取
# 连接器凭据，故保留子进程但减调用次数）。AP 侧合并以本地
# 收件箱为准，被覆盖的回执下轮同步会重新上传，不丢。
CACHE = os.path.expanduser("~/.config/ap2-relay/queue-cache.json")
TIMING = {}
# Altare 长轮询中转（主通道）：AP 长轮询挂着，指令秒送达、
# 回执秒回，预期总耗时 1-3 秒；GitHub 加密队列降为兜底。
# AP2_RELAY=0 关中转只走队列；AP2_RELAY_GRACE=秒：中转等
# 回执的宽限，超了同 id 落队列兜底（AP 旧版没长轮询/
# 中转抖动时不丢指令，同 id 只执行一次不重复办）。
RELAY_BASE = os.environ.get(
    "AP2_RELAY", "https://ap-relay.go.altare.global").rstrip("/")
RELAY_GRACE = float(os.environ.get("AP2_RELAY_GRACE", "30"))
LAST_TASK = {}  # 本进程刚发的任务，队列兜底同 id 重发用


def load_pairing():
    with open(PAIRING) as f:
        pair = json.load(f)
    repo = pair.get("repo", "")
    secret = pair.get("secret", "")
    if "/" not in repo:
        repo = "lxm5440-ai/" + repo
    if len(secret) < 12:
        sys.exit("配对信息不完整：先在 AP 里扫码连接 Muse")
    owner, name = repo.split("/", 1)
    return owner, name, secret


def relay_headers(secret, method, path, body: bytes):
    """中转签名：与 relay.py sign()/AP RelaySign 三方一致，
    path 含 query 逐字签，密钥不发出。"""
    ts, nonce = str(int(time.time())), uuid.uuid4().hex
    msg = b"\n".join([method.encode(), path.encode(),
                      ts.encode(), nonce.encode(), body])
    sig = hmac.new(secret.encode(), msg, hashlib.sha256).hexdigest()
    return {"X-AP-Timestamp": ts, "X-AP-Nonce": nonce,
            "X-AP-Signature": sig,
            "Content-Type": "application/json; charset=utf-8",
            # 默认 Python-urllib UA 被出站代理 403（实测），
            # 带正常 UA 才放行到中转域名
            "User-Agent": "AP2-Relay/1.0"}


def relay_request(secret, method, path, obj=None, timeout=10):
    """调中转，返回 (状态码, JSON或None)；网络错抛异常。"""
    body = b"" if obj is None else json.dumps(
        obj, ensure_ascii=False).encode()
    req = urllib.request.Request(
        RELAY_BASE + path, data=body if method == "POST" else None,
        method=method, headers=relay_headers(secret, method, path, body))
    def read_all(resp):
        # Altare 反代偶发截断响应（Content-Length 对不上，
        # 实测 IncompleteRead）：拿到多少算多少，JSON 解析
        # 失败上层按失败处理重试，不让异常打断等待
        try:
            return resp.read()
        except http.client.IncompleteRead as e:
            return e.partial or b""
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = read_all(resp)
            try:
                return resp.status, (json.loads(raw) if raw else None)
            except ValueError:
                return resp.status, None
    except urllib.error.HTTPError as e:
        raw = read_all(e)
        try:
            return e.code, (json.loads(raw) if raw else None)
        except ValueError:
            return e.code, None


def relay_send(task, secret):
    """指令发中转，成功 True。任务形状与队列任务一致，
    AP 进收件箱走同一执行层；ttlSec 给中转算过期。"""
    if not RELAY_BASE or RELAY_BASE == "0":
        return False
    body = dict(task)
    body["ttlSec"] = max(
        60, int((task["expiresAt"] - task["at"]) / 1000))
    try:
        code, _ = relay_request(secret, "POST", "/cmd", body, timeout=10)
        return code == 202
    except Exception:
        return False


def relay_wait_receipt(cmd_id, secret, timeout_s):
    """中转长轮询等回执，拿到终局回执 dict，超时/出错 None。
    单次挂最长 25 秒（中转上限 30，避反代超时），204 再挂。"""
    if not RELAY_BASE or RELAY_BASE == "0":
        return None
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        wait = max(1, min(25, int(deadline - time.time())))
        path = "/receipt?id=%s&timeout=%d" % (cmd_id, wait)
        try:
            code, obj = relay_request(
                secret, "GET", path, timeout=wait + 10)
        except Exception:
            return None
        if code == 200 and obj and obj.get("status") in TERMINAL:
            return obj
        if code not in (200, 204):
            return None
    return None


def wake_topic(secret, kind):
    """长连接唤醒主题：与 AP 侧 RelayWake.topic 同算法，
    secret 单向派生不可猜；只发信号不承载指令/密钥。"""
    digest = hashlib.sha256(
        ("%s|ap2-wake-v1|%s" % (secret, kind)).encode()).hexdigest()
    return "ap2wake-" + digest[:32]


def publish_wake(secret, kind="cmd"):
    """发唤醒信号叫 AP 立刻拉队列；失败静默，轮询兜底。
    默认关（见 ENABLE_WAKE）；打开时也只在后台线程发，
    网络丢包挂起不拖慢 send 主流程。"""
    if not ENABLE_WAKE:
        return False
    threading.Thread(
        target=_publish_wake_sync, args=(secret, kind),
        daemon=True).start()
    return True


def _publish_wake_sync(secret, kind="cmd"):
    try:
        req = urllib.request.Request(
            "https://ntfy.sh/" + wake_topic(secret, kind),
            data=b"w", method="POST")
        urllib.request.urlopen(req, timeout=10).close()
        return True
    except Exception:
        return False


def derive(secret, salt):
    return hashlib.pbkdf2_hmac("sha256", secret.encode(), salt, 120000, 32)


def decrypt(secret, envelope_text):
    env = json.loads(envelope_text)
    salt = base64.b64decode(env["salt"])
    iv = base64.b64decode(env["iv"])
    data = base64.b64decode(env["data"])
    plain = AESGCM(derive(secret, salt)).decrypt(iv, data, None)
    return plain.decode()


def encrypt(secret, plain):
    salt = os.urandom(16)
    iv = os.urandom(12)
    ct = AESGCM(derive(secret, salt)).encrypt(iv, plain.encode(), None)
    return json.dumps({
        "v": 1, "app": "AP2-Muse",
        "salt": base64.b64encode(salt).decode(),
        "iv": base64.b64encode(iv).decode(),
        "data": base64.b64encode(ct).decode(),
    })


def _cache_key(owner, repo, secret):
    # 缓存必须绑当前配对：换配对/换仓库后旧队列推上去会
    # 覆盖新队列（核查 2026-12-21）；只存指纹不存密钥
    return hashlib.sha256(
        ("%s/%s|%s" % (owner, repo, secret)).encode()).hexdigest()


def _cache_load(owner, repo, secret):
    try:
        with open(CACHE) as f:
            c = json.load(f)
        if (c.get("key") == _cache_key(owner, repo, secret)
                and time.time() - c.get("at", 0) < 600):
            return c["queue"]
    except Exception:
        pass
    return None


def _cache_save(queue, owner, repo, secret):
    try:
        with open(CACHE, "w") as f:
            json.dump({"at": time.time(),
                       "key": _cache_key(owner, repo, secret),
                       "queue": queue}, f)
    except Exception:
        pass


def fetch_queue(owner, repo, secret):
    out = subprocess.check_output(
        [GITHUB, "call-read-tool", "--name", "get_file_contents",
         "--arguments-json", json.dumps(
             {"owner": owner, "repo": repo, "path": QUEUE_FILE})],
        text=True)
    data = json.loads(out)
    text = data["result"]["content"][1]["resource"]["text"]
    queue = json.loads(decrypt(secret, text))
    _cache_save(queue, owner, repo, secret)
    return queue


def push_queue(owner, repo, secret, queue):
    body = encrypt(secret, json.dumps(queue, ensure_ascii=False))
    with tempfile.TemporaryDirectory() as d:
        with open(os.path.join(d, QUEUE_FILE), "w") as f:
            f.write(body)
        paths = os.path.join(d, "paths")
        with open(paths, "wb") as f:
            f.write(QUEUE_FILE.encode() + b"\0")
        subprocess.check_call(
            [GITHUB, "push-files", "--owner", owner, "--repo", repo,
             "--branch", "main", "--message", "ap-command",
             "--source-dir", d, "--paths-file", paths],
            stdout=subprocess.DEVNULL)


def normalize_commands(commands):
    """统一单发/批量参数形状：每件 {tool,args}。
    params 是 args 的兼容别名（手写批量常用），只给 text
    直达文本的包成 {text:…}，args 给 JSON 字符串的解一层；
    与 AP 端 ApCommandLogic.oneCommand 同一认法，单件走
    send() 直发也不丢 params/text（以前单件只取 args，
    params/text 会被默默丢掉变成空参）。"""
    if not isinstance(commands, list) or not 1 <= len(commands) <= 200:
        sys.exit("指令要给 1-200 件工具（200 是防失控顶，"
                 "正常批量远够不到）")
    out = []
    for c in commands:
        if not isinstance(c, dict) or not c.get("tool"):
            sys.exit("每件指令要给 tool 工具名：%r" % (c,))
        args = c.get("args", c.get("params"))
        if isinstance(args, str):
            try:
                args = json.loads(args)
            except ValueError:
                args = {"text": args}
        if args is None:
            text = c.get("text", "")
            args = {"text": text} if text else {}
        if not isinstance(args, dict):
            sys.exit("工具 %s 的参数要是 JSON 对象" % c["tool"])
        out.append({"tool": c["tool"], "args": args})
    return out


def build_task(commands, ttl_ms=10 * 60_000):
    commands = normalize_commands(commands)
    cmd_id = "cmd-" + uuid.uuid4().hex
    now = int(time.time() * 1000)
    task = {
        "id": cmd_id, "type": "ap-command", "v": 1,
        "status": "待 AP 执行", "at": now,
        "expiresAt": now + ttl_ms, "stopOnError": True,
    }
    if len(commands) == 1:
        task["tool"] = commands[0]["tool"]
        task["args"] = commands[0].get("args", {})
        task["text"] = "直控指令：" + commands[0]["tool"]
    else:
        task["commands"] = commands
        task["text"] = "直控指令：批量 %d 件" % len(commands)
    return task


def send_queue(task, owner, repo, secret):
    """指令落 GitHub 加密队列（兜底通道）。推送撞车
    （AP 同时在同步）就重新拉队列合并再推，最多 3 次，
    同 id 已在队列不重复发。"""
    cmd_id = task["id"]
    last_err = None
    for attempt in range(3):
        try:
            queue = (_cache_load(owner, repo, secret)
                     if attempt == 0 else None)
            if queue is None:
                queue = fetch_queue(owner, repo, secret)
            if any(t.get("id") == cmd_id for t in queue):
                return cmd_id
            queue.append(task)
            push_queue(owner, repo, secret, queue)
            _cache_save(queue, owner, repo, secret)
            TIMING["t1_pushed"] = time.time()
            publish_wake(secret, "cmd")
            return cmd_id
        except subprocess.CalledProcessError as e:
            last_err = e
            time.sleep(2)
    sys.exit("指令没发出去（中转推送失败）：%s" % last_err)


def send(commands, ttl_ms=10 * 60_000):
    """发一条指令（commands 为 [{tool,args},...]），返回指令 id。
    Altare 中转优先（秒送达），发不出去立刻落队列兜底；
    中转发出但宽限内没回执，wait_receipt 里同 id 落队列。"""
    task = build_task(commands, ttl_ms)
    owner, repo, secret = load_pairing()
    TIMING["t0_send"] = time.time()
    LAST_TASK.clear()
    LAST_TASK.update(task)
    if relay_send(task, secret):
        TIMING["mode"] = "relay"
        TIMING["t1_pushed"] = time.time()
        return task["id"]
    TIMING["mode"] = "queue"
    return send_queue(task, owner, repo, secret)


def _print_receipt(t):
    _print_timing(t)
    print(t.get("result", ""))
    print(json.dumps(t.get("receipts", []),
                     ensure_ascii=False, indent=2))
    return 0 if t.get("status") == "已执行" else 1


def wait_receipt(cmd_id, timeout_s, initial_delay_s=0.0):
    owner, repo, secret = load_pairing()
    # 中转优先等回执：本进程中转发的等宽限秒数，单独 wait
    # 的先短等 6 秒探中转有没有；拿到终局直接报。没拿到且
    # 本进程有任务存底，同 id 落队列兜底再走队列等待——
    # AP 旧版没长轮询、中转抖动、工具执行超宽限都走这条，
    # 同 id 只执行一次，队列回执与中转回执同形状。
    # 宽限不能吃满总等待：至少留一半给队列兜底，
    # 否则等满了才发现没时间落队列（实测踩过）
    relay_wait = (min(RELAY_GRACE,
                      max(5, timeout_s - min(60, timeout_s // 2)))
                  if TIMING.get("mode") == "relay"
                  else min(6, timeout_s))
    if relay_wait > 0:
        t = relay_wait_receipt(cmd_id, secret, relay_wait)
        if t is not None:
            return _print_receipt(t)
        timeout_s = max(0, timeout_s - relay_wait)
        if TIMING.get("mode") == "relay" and LAST_TASK.get("id") == cmd_id:
            if timeout_s <= 0:
                print("中转等了 %d 秒没等到回执：AP 可能没开/没网，"
                      "指令过期后不会执行；不要重发同一条，"
                      "用 wait %s 继续等回执" % (relay_wait, cmd_id))
                return 2
            print("中转宽限内没回执，同 id 落队列兜底…")
            TIMING["mode"] = "queue"
            send_queue(dict(LAST_TASK), owner, repo, secret)
    deadline = time.time() + timeout_s
    # 长连接等回执唤醒：AP 同步回执后发信号，这里立刻醒来读；
    # 订阅失败/没信号则 0.2 秒间隔轮询兜底（实际节奏由
    # 每轮仓库拉取耗时决定，0.2 秒只是拉取间的最小间隔）。
    # 幂等兜底：等不到回执只报超时，绝不重发同一指令——
    # AP 侧 ExecutedLedger 防重执行，重发只会制造假成功/重复办
    woke = threading.Event()

    def listen():
        try:
            url = "https://ntfy.sh/%s/json" % wake_topic(secret, "rcpt")
            with urllib.request.urlopen(
                    url, timeout=max(10, timeout_s)) as resp:
                for raw in resp:
                    try:
                        ev = json.loads(raw.decode()).get("event")
                    except Exception:
                        continue
                    if ev == "message":
                        woke.set()
                        return
        except Exception:
            pass

    if ENABLE_WAKE:
        threading.Thread(target=listen, daemon=True).start()
    if initial_delay_s > 0:
        # 刚推完队列 AP 多半还没轮询到，先等一小会儿，
        # 不白烧一轮 2-4 秒的仓库拉取
        woke.wait(timeout=min(initial_delay_s, timeout_s))
        woke.clear()
    while time.time() < deadline:
        try:
            queue = fetch_queue(owner, repo, secret)
            for t in queue:
                if t.get("id") == cmd_id and t.get("status") in TERMINAL:
                    return _print_receipt(t)
        except Exception:
            pass  # 单次拉取抖动不打断等待，继续等回执
        woke.wait(timeout=min(0.2, max(0.05, deadline - time.time())))
        woke.clear()
    print("等了 %d 秒没等到回执：AP 可能没开/没网，指令过期后不会执行；"
          "不要重发同一条，用 wait %s 继续等回执" % (timeout_s, cmd_id))
    return 2


def _print_timing(t):
    """五点时间戳：发出/推完/AP收到/AP办完/回执到手。"""
    now = time.time()
    t0 = TIMING.get("t0_send")
    t1 = TIMING.get("t1_pushed")
    at = t.get("at", 0) / 1000
    recv = t.get("receivedAt", 0) / 1000
    fin = t.get("finishedAt", 0) / 1000
    parts = []
    if t0 and t1:
        parts.append("推送%.1fs" % (t1 - t0))
    if t1 and recv:
        parts.append("送达%.1fs" % (recv - t1))
    if recv and fin:
        parts.append("执行%.1fs" % (fin - recv))
    if fin:
        parts.append("回执%.1fs" % (now - fin))
    if t0:
        parts.append("总%.1fs" % (now - t0))
    if parts:
        print("耗时：" + " / ".join(parts))


def main():
    ap = argparse.ArgumentParser(description="Muse 直控 AP 指令")
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("send")
    p.add_argument("tool")
    p.add_argument("args", nargs="?", default="{}")
    p.add_argument("--wait", type=int, default=120)
    p = sub.add_parser("batch")
    p.add_argument("commands")
    p.add_argument("--wait", type=int, default=180)
    p = sub.add_parser("wait")
    p.add_argument("id")
    p.add_argument("--wait", type=int, default=120)
    sub.add_parser("list")
    a = ap.parse_args()

    if a.cmd == "send":
        cmd_id = send([{"tool": a.tool, "args": json.loads(a.args)}])
        print("指令已发：" + cmd_id)
        return wait_receipt(cmd_id, a.wait, initial_delay_s=0.8) if a.wait > 0 else 0
    if a.cmd == "batch":
        # params 别名/text 直达在 send() 里统一成协议 args，
        # 单发批量同一认法，这里不重复转
        cmd_id = send(json.loads(a.commands))
        print("指令已发：" + cmd_id)
        return wait_receipt(cmd_id, a.wait, initial_delay_s=0.8) if a.wait > 0 else 0
    if a.cmd == "wait":
        return wait_receipt(a.id, a.wait)
    if a.cmd == "list":
        owner, repo, secret = load_pairing()
        for t in fetch_queue(owner, repo, secret):
            if t.get("type") == "ap-command":
                print(t.get("id"), t.get("status"),
                      t.get("text", "")[:60])
        return 0
    return 0


if __name__ == "__main__":
    sys.exit(main())
