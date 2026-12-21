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
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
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
    if not isinstance(commands, list) or not 1 <= len(commands) <= 8:
        sys.exit("指令要给 1-8 件工具")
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


def send(commands, ttl_ms=10 * 60_000):
    """发一条指令（commands 为 [{tool,args},...]），返回指令 id。
    推送撞车（AP 同时在同步）就重新拉队列合并再推，最多 3 次，
    同 id 已在队列不重复发。"""
    commands = normalize_commands(commands)
    owner, repo, secret = load_pairing()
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
    last_err = None
    TIMING["t0_send"] = time.time()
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


def wait_receipt(cmd_id, timeout_s, initial_delay_s=0.0):
    owner, repo, secret = load_pairing()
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
                    _print_timing(t)
                    print(t.get("result", ""))
                    print(json.dumps(t.get("receipts", []),
                                     ensure_ascii=False, indent=2))
                    return 0 if t.get("status") == "已执行" else 1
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
