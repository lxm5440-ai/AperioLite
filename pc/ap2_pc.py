#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""AP 电脑端入口+遥控执行核心：75 种 kind 分发、局域网/打洞/云端队列、
Clash 管理入口。界面在 ap2_gui.py，具体实现在 ap2_handlers.py，
传输层在 ap2_transport.py，协议真源 protocol.json。"""
import base64, csv, getpass, hashlib, hmac, ipaddress, json, os, platform
import re, secrets, shutil, signal, socket, subprocess, sys, threading, time
import urllib.request, urllib.error, zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse, parse_qs

import ap2_protocol

try:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
except ImportError:
    AESGCM = None

try:
    import clash_pc
except Exception:
    clash_pc = None

VERSION = "2.2"
BASE = Path(sys.executable).parent if getattr(sys, "frozen", False) else Path(__file__).parent

PC_VERSION = VERSION
HERE = os.path.dirname(os.path.abspath(
    sys.executable if getattr(sys, "frozen", False) else __file__))


def _data_dir():
    """配置/日志目录：打包 exe 后 __file__ 在临时解压目录，配置必须存用户目录。"""
    env = os.environ.get("AP2_PC_DATA_DIR")
    if env:
        return env
    if getattr(sys, "frozen", False):
        if os.name == "nt":
            base = os.environ.get("APPDATA") or os.path.expanduser("~")
            return os.path.join(base, "AP2-PC")
        return os.path.join(os.path.expanduser("~"), ".ap2-pc")
    return HERE


DATA_DIR = _data_dir()
os.makedirs(DATA_DIR, exist_ok=True)
CONFIG = os.path.join(DATA_DIR, "ap2_pc_config.json")
# 旧版配置在程序目录：迁到用户目录，别让用户重配
_legacy_cfg = os.path.join(HERE, "ap2_pc_config.json")
if DATA_DIR != HERE and not os.path.exists(CONFIG) and os.path.exists(_legacy_cfg):
    try:
        shutil.copyfile(_legacy_cfg, CONFIG)
    except Exception:
        pass
IS_WIN = os.name == "nt"
IS_MAC = sys.platform == "darwin"
HOME = os.path.expanduser("~")  # 仅作默认值；运行时用 home_dir() 取最新值

# 跨端协议唯一真源 protocol.json（ap2_protocol 加载）：kind 表、
# 确认表、shell 危险词、协议常量、上限都在那里改，不许在这里抄。
# 手机端 PcProtocol.kt 由 tools/gen_pc_protocol.py 从它生成，
# CI 跑 tools/check_pc_protocol.py 校验两端 kind/参数/确认一致。
DANGEROUS = ap2_protocol.DANGEROUS
CONFIRM_REQUIRED = ap2_protocol.CONFIRM_REQUIRED
LAN_PORT = ap2_protocol.CONSTANTS["lan_port"]
PAIR_CODE_MIN = ap2_protocol.CONSTANTS["pair_code_min"]
RESULT_MAX = ap2_protocol.CONSTANTS["result_max"]
BATCH_MAX = ap2_protocol.CONSTANTS["batch_max"]

# 上限（防大文件/长输出拖死队列与手机端，数值在 protocol.json limits）
FILE_GET_MAX = ap2_protocol.LIMITS["file_get_max"]
FILE_PUT_MAX = ap2_protocol.LIMITS["file_put_max"]
DOWNLOAD_MAX = ap2_protocol.LIMITS["download_max"]
ZIP_SRC_MAX = ap2_protocol.LIMITS["zip_src_max"]
UNZIP_MAX = ap2_protocol.LIMITS["unzip_max"]
SEARCH_MAX_RESULTS = ap2_protocol.LIMITS["search_max_results"]
SEARCH_MAX_DEPTH = ap2_protocol.LIMITS["search_max_depth"]
SEARCH_TIME_LIMIT = ap2_protocol.LIMITS["search_time_limit_s"]
TYPE_TEXT_MAX = ap2_protocol.LIMITS["type_text_max"]
SHELL_TIMEOUT = ap2_protocol.LIMITS["shell_timeout_s"]
OUTPUT_MAX = RESULT_MAX
HASH_MAX = ap2_protocol.LIMITS["hash_max"]
COPY_MAX = ap2_protocol.LIMITS["copy_max"]
SCAN_MAX_FILES = ap2_protocol.LIMITS["scan_max_files"]
SCAN_TIME_LIMIT = ap2_protocol.LIMITS["scan_time_limit_s"]

CFG = {}
SECRET = ""
QUEUE_FILE = "ap2-pc-queue.enc"
UDP = None


# ---------- 日志：本地 ap2_pc.log，512KB 轮转保留 3 份 ----------
_log_lock = threading.Lock()
_log_ready = False


def log(msg):
    global _log_ready
    line = "%s %s" % (time.strftime("%Y-%m-%d %H:%M:%S"), msg)
    with _log_lock:
        try:
            path = os.environ.get("AP2_PC_LOG") or os.path.join(
                DATA_DIR, "ap2_pc.log")
            if os.path.exists(path) and os.path.getsize(path) > 512_000:
                for i in (2, 1):
                    src = "%s.%d" % (path, i)
                    if os.path.exists(src):
                        os.replace(src, "%s.%d" % (path, i + 1))
                os.replace(path, path + ".1")
            with open(path, "a", encoding="utf-8") as f:
                f.write(line + "\n")
            _log_ready = True
        except Exception:
            pass  # 日志写不了不能拖死主功能


def home_dir():
    return os.path.expanduser("~")


def recv_dir():
    dest = os.path.join(home_dir(), "AP2接收")
    os.makedirs(dest, exist_ok=True)
    return dest


def unique_path(path):
    """同名不覆盖：a.txt -> a-1.txt -> a-2.txt（下载/接收/压缩产物共用）。"""
    if not os.path.exists(path):
        return path
    stem, ext = os.path.splitext(path)
    for i in range(1, 1000):
        cand = "%s-%d%s" % (stem, i, ext)
        if not os.path.exists(cand):
            return cand
    return path


def human_size(n):
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if n < 1024 or unit == "TB":
            return "%.1f%s" % (n, unit) if unit != "B" else "%dB" % n
        n = n / 1024.0


def decode_bytes(raw):
    """Windows 中文输出常是 GBK，依次试 UTF-8 / GB18030，避免乱码。"""
    if not raw:
        return ""
    for enc in ("utf-8", "gb18030"):
        try:
            return raw.decode(enc)
        except (UnicodeDecodeError, LookupError):
            continue
    return raw.decode("utf-8", errors="replace")


RUN_OUTPUT_CAP = 2_000_000  # 单路输出最多留 2MB，其余排空丢弃


def _kill_tree(proc):
    """杀整棵进程树：只杀 shell 本体，子命令还会继续跑。"""
    try:
        if IS_WIN:
            subprocess.run(["taskkill", "/T", "/F", "/PID", str(proc.pid)],
                           capture_output=True, timeout=5)
        else:
            try:
                os.killpg(proc.pid, signal.SIGTERM)
            except Exception:
                proc.terminate()
            try:
                proc.wait(timeout=2)
                return
            except Exception:
                pass
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except Exception:
                proc.kill()
    except Exception:
        try:
            proc.kill()
        except Exception:
            pass


def _close_proc_pipes(proc):
    """关子进程三条管道：常驻几个月每命令漏 2 个 fd 会撞上限，
    ResourceWarning 刷屏也是它。重复关/已关都无害。"""
    for stream in (proc.stdin, proc.stdout, proc.stderr):
        try:
            if stream is not None:
                stream.close()
        except Exception:
            pass


def run_cmd(cmd, timeout=20, input_text=None, shell=False, cwd=None,
            env_extra=None):
    """跑命令拿 (退出码, 合并输出文本)。超时杀进程树并抛
    TimeoutExpired。输出限长排空：狂喷输出不撑爆内存，
    管道也不塞满把命令堵死。"""
    env = dict(os.environ, PYTHONIOENCODING="utf-8")
    if env_extra:
        env.update(env_extra)
    kwargs = {}
    if IS_WIN:
        kwargs["creationflags"] = subprocess.CREATE_NEW_PROCESS_GROUP
    else:
        kwargs["start_new_session"] = True
    proc = subprocess.Popen(
        cmd, shell=shell, stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        stdin=subprocess.PIPE if input_text is not None
        else subprocess.DEVNULL,
        cwd=cwd or home_dir(), env=env, **kwargs)
    bufs = {0: bytearray(), 1: bytearray()}
    truncated = [False]

    def drain(stream, idx):
        try:
            while True:
                chunk = stream.read(65536)
                if not chunk:
                    break
                room = RUN_OUTPUT_CAP - len(bufs[idx])
                if room > 0:
                    bufs[idx] += chunk[:room]
                if len(chunk) > room:
                    truncated[0] = True
        except Exception:
            pass

    readers = [threading.Thread(target=drain, args=(proc.stdout, 0),
                                 daemon=True),
               threading.Thread(target=drain, args=(proc.stderr, 1),
                                 daemon=True)]
    for t in readers:
        t.start()
    if input_text is not None:
        def feed():
            try:
                proc.stdin.write(input_text.encode("utf-8"))
                proc.stdin.close()
            except Exception:
                pass
        threading.Thread(target=feed, daemon=True).start()
    try:
        rc = proc.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        _kill_tree(proc)
        try:
            proc.wait(timeout=5)
        except Exception:
            pass
        for t in readers:
            t.join(timeout=2)
        _close_proc_pipes(proc)
        raise subprocess.TimeoutExpired(cmd, timeout)
    for t in readers:
        t.join(timeout=2)
    _close_proc_pipes(proc)
    out = decode_bytes(bytes(bufs[0])) + decode_bytes(bytes(bufs[1]))
    if truncated[0]:
        out += "\n…（输出太长已截断）"
    return rc, out


def run_ps(script, timeout=20, input_text=None, sta=False, env_extra=None):
    """Windows PowerShell，强制 UTF-8 输出防中文乱码。
    sta=True 给剪贴板/窗体类 COM 用（单线程套间，否则 Clipboard 报错）。"""
    full = "[Console]::OutputEncoding=[Text.Encoding]::UTF8; " + script
    cmd = ["powershell", "-NoProfile"]
    if sta:
        cmd.append("-STA")
    cmd += ["-Command", full]
    return run_cmd(cmd, timeout=timeout, input_text=input_text,
                   env_extra=env_extra)


def ps_quote(s):
    return "'" + str(s).replace("'", "''") + "'"


def safe_home_path(path):
    """把路径解析成绝对路径，并要求落在用户目录内；否则返回 None。
    写类操作（mkdir/rename/delete/zip/unzip/file-search）都走这道门，
    防误删/误改系统目录。"""
    if not path or not str(path).strip():
        return None
    p = os.path.realpath(os.path.expanduser(str(path).strip()))
    home = os.path.realpath(home_dir())
    if p == home or p.startswith(home + os.sep):
        return p
    return None


# ---------- 配置：损坏/缺项明说并备份，不直接崩 ----------
def _backup_bad_config(reason):
    stamp = time.strftime("%Y%m%d-%H%M%S")
    bad = CONFIG + ".bad-" + stamp
    try:
        os.replace(CONFIG, bad)
        print("配置文件%s，已备份为 %s，重新配对即可（旧密钥不再使用，"
              "AP2 里也要重新配对）。" % (reason, os.path.basename(bad)))
        log("config bad (%s), backed up to %s" % (reason, bad))
    except Exception as e:
        print("配置文件%s，且备份失败（%s），请手动删掉 %s 后重启。"
              % (reason, e, CONFIG))


def _chmod_private(path):
    """配置/配对文件含令牌和密钥：尽量只让本人可读（Windows 忽略）。"""
    try:
        os.chmod(path, 0o600)
    except Exception:
        pass


def ask_token():
    """分步引导建 GitHub 令牌，输入不回显。"""
    print("需要一个 GitHub 令牌（访问凭证，只存这台电脑）：")
    print("1. 浏览器打开 https://github.com/settings/tokens?type=beta")
    print("2. 点 Generate new token（生成新令牌）")
    print("3. Repository access（仓库范围）选 Only select repositories，只勾中转仓库")
    print("4. Permissions 里 Contents（内容）选 Read and write（读写），其他不用勾")
    print("5. Expiration（有效期）选最长或 No expiration（不过期），生成后复制")
    try:
        return getpass.getpass("粘贴令牌（输入不显示，粘贴后回车）：").strip()
    except Exception:
        return input("粘贴令牌：").strip()


PAIR_CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"


def new_pair_code():
    """新长期连接码：16 位字母数字（去易混字符），与手机端同算法。"""
    return "".join(secrets.choice(PAIR_CODE_ALPHABET) for _ in range(16))


def is_weak_pair_code(code):
    code = str(code or "").strip()
    return len(code) < 12 or (len(code) <= 8 and code.isdigit())


def _save_config(cfg):
    with open(CONFIG, "w", encoding="utf-8") as f:
        json.dump(cfg, f, ensure_ascii=False)
    _chmod_private(CONFIG)


def rotate_pair_code():
    """轮换局域网连接码：旧码立刻失效，手机端要填/扫新码。"""
    if not os.path.exists(CONFIG):
        print("还没配对，先正常启动一次完成配对再轮换。")
        return 1
    with open(CONFIG, encoding="utf-8") as f:
        cfg = json.load(f)
    cfg["pair_code"] = new_pair_code()
    cfg["pair_code_rotated_at"] = int(time.time())
    _save_config(cfg)
    print("新连接码：" + cfg["pair_code"])
    print("旧码已失效。手机 AP2 设备空间把连接码改成这个新码"
          "（或重启电脑端后扫局域网二维码），再点连接/测试。")
    return 0


def rotate_secret():
    """轮换云端中转配对密钥：旧密钥立刻失效，手机要重新扫码配对。"""
    if not os.path.exists(CONFIG):
        print("还没配对，先正常启动一次完成配对再轮换。")
        return 1
    with open(CONFIG, encoding="utf-8") as f:
        cfg = json.load(f)
    cfg["secret"] = base64.urlsafe_b64encode(
        secrets.token_bytes(24)).decode().rstrip("=")
    cfg["secret_rotated_at"] = int(time.time())
    _save_config(cfg)
    payload = json.dumps({"app": "AP2", "kind": "pc-relay",
                          "provider": cfg.get("provider", "github"),
                          "repo": cfg.get("repo", ""),
                          "secret": cfg["secret"]})
    pair_path = os.path.join(DATA_DIR, "配对信息.txt")
    with open(pair_path, "w", encoding="utf-8") as f:
        f.write(payload)
    _chmod_private(pair_path)
    print("中转密钥已轮换，旧密钥已失效。")
    print("手机 AP2 设备空间重新扫码/粘贴配对（新配对信息在 "
          "配对信息.txt），配对前云端远程连不上，局域网直连不受影响。")
    return 0


def load_config():
    if os.path.exists(CONFIG):
        try:
            with open(CONFIG, encoding="utf-8") as f:
                cfg = json.load(f)
            if not isinstance(cfg, dict):
                raise ValueError("配置不是 JSON 对象")
        except Exception as e:
            _backup_bad_config("损坏（%s）" % e)
            cfg = None
        if cfg is not None:
            cfg["provider"] = "github"  # 中转统一 GitHub，旧值忽略
            if not cfg.get("secret"):
                _backup_bad_config("缺配对密钥 secret")
            else:
                missing = [k for k in ("repo", "token") if not cfg.get(k)]
                if missing:
                    print("配置缺 %s，补填一下（密钥保留，不用重新配对）："
                          % "、".join(missing))
                    if "repo" in missing:
                        cfg["repo"] = input(
                            "GitHub 中转仓库（用户名/仓库名）：").strip()
                    if "token" in missing:
                        cfg["token"] = ask_token()
                    cfg.setdefault("pair_code", "")
                    with open(CONFIG, "w", encoding="utf-8") as f:
                        json.dump(cfg, f, ensure_ascii=False)
                    _chmod_private(CONFIG)
                cfg.setdefault("pair_code", "")
                cfg["account"] = cfg["repo"].split("/")[0]
                return cfg
    print("首次配对，两种方式选一：")
    print("1 粘贴 AP2 设备空间复制的电脑配对信息（JSON）")
    print("2 本机生成配对二维码，AP2 扫码（需先填 GitHub 中转仓库）")
    cfg = {}
    while True:
        choice = input("选 1 或 2：").strip()
        try:
            if choice == "1":
                raw = input("粘贴配对 JSON：").strip()
                o = json.loads(raw)
                if not o.get("secret"):
                    raise ValueError("配对信息里没有 secret")
                cfg = {"provider": "github",
                       "repo": o.get("repo", ""), "secret": o["secret"]}
            elif choice == "2":
                cfg["provider"] = "github"
                cfg["repo"] = input(
                    "GitHub 中转仓库（用户名/仓库名，私有仓库）：").strip()
                cfg["secret"] = base64.urlsafe_b64encode(
                    secrets.token_bytes(24)).decode().rstrip("=")
                payload = json.dumps({"app": "AP2", "kind": "pc-relay",
                                      "provider": cfg["provider"],
                                      "repo": cfg.get("repo", ""),
                                      "secret": cfg["secret"]})
                _pair_path = os.path.join(DATA_DIR, "配对信息.txt")
                with open(_pair_path, "w", encoding="utf-8") as f:
                    f.write(payload)
                _chmod_private(_pair_path)
                try:
                    import qrcode
                    qrcode.make(payload).save(
                        os.path.join(DATA_DIR, "配对二维码.png"))
                    print("已生成 配对二维码.png，用 AP2 设备空间扫码配对")
                except ImportError:
                    print("没装 qrcode 库（可选），配对信息在 配对信息.txt，"
                          "装法：pip install qrcode")
            else:
                print("只能选 1 或 2")
                continue
            break
        except Exception as e:
            print("配对信息不对（%s），重新选一次。" % e)
    if "/" not in cfg.get("repo", ""):
        user = input("GitHub 用户名：").strip()
        cfg["repo"] = user + "/" + cfg.get("repo", "")
    cfg["account"] = cfg["repo"].split("/")[0]
    cfg["token"] = ask_token()
    cfg["pair_code"] = input(
        "局域网连接码（留空自动生成 16 位强码，推荐；"
        "自己填至少 12 位，AP2 填同一个）：").strip()
    if not cfg["pair_code"]:
        cfg["pair_code"] = new_pair_code()
        cfg["pair_code_rotated_at"] = int(time.time())
        print("已生成连接码：" + cfg["pair_code"] +
              "（AP2 设备空间填同一个，或启动后扫二维码）")
    elif is_weak_pair_code(cfg["pair_code"]):
        print("提醒：这个连接码偏弱（太短），建议留空自动生成，"
              "或之后运行 --rotate-pair-code 轮换。")
    with open(CONFIG, "w", encoding="utf-8") as f:
        json.dump(cfg, f, ensure_ascii=False)
    _chmod_private(CONFIG)
    print("配对完成，配置已存本机 ap2_pc_config.json")
    return cfg


# ---------- 加密队列（GitHub 中转） ----------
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


class _GithubRedirectHandler(urllib.request.HTTPRedirectHandler):
    """带 GitHub 令牌的请求只许在 api.github.com 内重定向：
    urllib 默认会把 Authorization 头带到重定向目标。"""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        host = (urlparse(newurl).hostname or "").lower()
        if not newurl.startswith("https://") or host != "api.github.com":
            raise urllib.error.HTTPError(
                newurl, code, "重定向到非 GitHub 地址，已拒绝",
                headers, fp)
        return super().redirect_request(req, fp, code, msg,
                                        headers, newurl)


_gh_opener = None


def http(method, url, body=None, headers=None, return_headers=False):
    global _gh_opener
    req = urllib.request.Request(url, data=body, method=method,
                                 headers=headers or {})
    if _gh_opener is None:  # opener 复用，免每轮询重建 handler 链
        _gh_opener = urllib.request.build_opener(_GithubRedirectHandler())
    try:
        with _gh_opener.open(req, timeout=15) as r:
            text = r.read().decode()
            if return_headers:
                return r.status, text, dict(r.headers.items())
            return r.status, text
    except urllib.error.HTTPError as e:
        text = e.read().decode(errors="ignore")
        if return_headers:
            return e.code, text, dict(e.headers.items()) if e.headers else {}
        return e.code, text


# 队列 ETag 缓存：If-None-Match 命中回 304，GitHub 对授权的
# 条件请求 304 不计入限额，轮询可从 5 秒提到 2 秒不烧额度。
_queue_cache = {"etag": None, "queue": None, "sha": None}


def fetch_queue():
    url = ("https://api.github.com/repos/%s/contents/%s"
           % (CFG["repo"], QUEUE_FILE))
    headers = {"Authorization": "Bearer " + CFG["token"],
               "Accept": "application/vnd.github+json"}
    if _queue_cache["etag"]:
        headers["If-None-Match"] = _queue_cache["etag"]
    res = http("GET", url, headers=headers, return_headers=True)
    code, text = res[0], res[1]
    resp_headers = res[2] if len(res) > 2 else {}
    if code == 304 and _queue_cache["queue"] is not None:
        # 深拷贝：主循环会改 item 状态，不能污染缓存原件
        return (json.loads(json.dumps(_queue_cache["queue"])),
                _queue_cache["sha"])
    if code == 404:
        _queue_cache.update(etag=None, queue=None, sha=None)
        return [], None
    if code != 200:
        raise RuntimeError("GitHub 读取失败 %s" % code)
    o = json.loads(text)
    raw = base64.b64decode(o["content"]).decode()
    queue = json.loads(decrypt(raw))
    if not isinstance(queue, list):
        # 云端队列损坏：抛错走重试，绝不当空队列覆盖回去
        raise RuntimeError("云端队列已损坏，未覆盖")
    etag = None
    for k, v in resp_headers.items():
        if k.lower() == "etag":
            etag = v
            break
    _queue_cache.update(
        etag=etag,
        queue=json.loads(json.dumps(queue)) if etag else None,
        sha=o["sha"])
    return queue, o["sha"]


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


# ---------- 能力清单：手机端按这个显示按钮，没有的别显示 ----------
def _has_pillow():
    try:
        import PIL.ImageGrab  # noqa
        return True
    except Exception:
        return False


_caps_cache = {"at": 0.0, "caps": None}


def capabilities():
    # 60 秒缓存：心跳/局域网反复问能力时免重复 which 扫 PATH+试导入；
    # 装了新工具最多 1 分钟后能力表自动跟上。返回拷贝防调用方改缓存。
    # 每个 kind 在什么平台/有什么工具时声明，写在 protocol.json 的
    # capability 条件里，这里只给探针（平台/which/模块/背光）。
    now = time.time()
    if _caps_cache["caps"] is not None and now - _caps_cache["at"] < 60:
        return list(_caps_cache["caps"])
    platform_name = ("windows" if IS_WIN else
                     "macos" if IS_MAC else "linux")

    def has_module(name):
        if name == "clash_pc":
            return clash_pc is not None
        if name == "PIL.ImageGrab":
            return _has_pillow()
        return False

    def backlight():
        return (os.path.isdir("/sys/class/backlight")
                and bool(os.listdir("/sys/class/backlight")))

    result = ap2_protocol.capabilities_for(
        platform_name, shutil.which, has_module, backlight)
    _caps_cache.update(at=now, caps=list(result))
    return result


# help 简表由 protocol.json 生成（ap2_protocol.help_text），不手写
HELP_TEXT = ap2_protocol.HELP_TEXT


# 拆分后的实现模块：名字再导出到本模块，旧调用方/单测
# ap2_pc.execute、ap2_pc.LanHandler 等入口不变。
from ap2_handlers import (
    _win_key, _win_volume, _win_type_text, _VK, _vk_of, _win_key_combo,
    _do_volume, _mac_volume, _linux_volume, _do_media, _do_notify,
    _do_type_text, _do_key, _do_mouse, _do_window_list, _PROTECTED_PROCS,
    _do_kill_process, _do_disk, _do_battery, _local_ips, _do_network,
    _do_uptime, _do_power, _SKIP_DIRS, _do_file_search, _do_zip, _do_unzip,
    _do_mkdir, _do_rename, _do_delete_file, _do_wake, _do_sysinfo,
    _do_file_hash, _scan_dir, _do_dir_size, _do_recent_files, _do_net_ping,
    _do_processes, _do_process_info, _CRITICAL_SERVICES, _do_services,
    _do_service_control, _clip_text, _do_clipboard_image, _do_wifi,
    _do_brightness, _do_copy_file, _do_trash_file, _do_reveal,
    _host_is_private, _validate_download_url, _DownloadRedirectHandler,
    _UIA_PREAMBLE, _uia_script, _do_ui_tree, _uia_find, _do_ui_click,
    _do_ui_set_text, _do_ui_read, _do_browser_open, _do_browser_search,
    _do_browser_fetch, WAKE_WORDS, _wake_state, parse_voice_command,
    _do_voice_command, _do_voice_wake_status, start_wake_listener,
    _memory_file, _load_memory, _do_memory_put, _do_memory_get,
    _do_screenshot_translate, _plugin_dir, _do_plugin_list, _do_plugin_run,
    _do_model_config_export, _do_model_config_import, _call_state,
    _do_voice_speak, _do_voice_call)
from ap2_transport import (
    hmac_b64, init_udp, stun_endpoint, _udp_seen, _udp_seen_lock,
    _nonce_ts_ok, _nonce_fresh, udp_server, LAN_COMMAND_MAX,
    LAN_UPLOAD_MAX, _lan_fails, _lan_lock, _lan_dedup, _lan_dedup_lock,
    _lan_upload_reserved, LAN_RECV_QUOTA, _lan_dedup_claim,
    _lan_dedup_complete, _lan_dedup_abandon, _lan_client_ok,
    LAN_AUTH_WINDOW_MS, LAN_AUTH_ITERATIONS, LAN_AUTH_HEADERS,
    _lan_key_cache, _lan_key_lock, _lan_nonce_seen, _lan_nonce_lock,
    _lan_legacy_log_at, _lan_derive_key, _lan_canonical, _lan_sign,
    _lan_sign_response, _lan_headers, _lan_nonce_record, _lan_verify,
    _lan_note_fail, LanServer, LanHandler, lan_ips, show_lan_qr, _lock_fh,
    acquire_single_instance, codespace_public_url)


# ---------- execute：统一入口，确认门 + 异常兜底 + 日志 ----------
_clash_mgr = None


def _do_clash(text):
    """电脑内置 Clash：远程只许状态/启停/更新订阅/测连通/系统代理。
    订阅链接是秘密，只在电脑本机填，不走手机远程通道。"""
    global _clash_mgr
    if clash_pc is None:
        return False, "电脑端缺 Clash 模块（clash_pc.py），更新电脑端程序"
    action = (text or "").strip()
    if "http://" in action or "https://" in action:
        return False, ("订阅链接不要远程发，只在电脑上填："
                       "双击「电脑Clash设置.bat」或运行 "
                       "python ap2_pc.py --clash setup")
    if _clash_mgr is None:
        _clash_mgr = clash_pc.ClashManager(data_dir=DATA_DIR)
    return _clash_mgr.handle(action or "status")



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
    m = re.search(r"(?:把|将)?(.+?)(?:改名为|重命名为|改成|改名成)(.+)$", core)
    if m and any(k in core for k in ("改名", "重命名")):
        old = _extract_path(m.group(1)) or _clean_target(m.group(1))
        new = _extract_path(m.group(2)) or _clean_target(m.group(2))
        if old and new and os.sep not in new and "/" not in new:
            new = os.path.join(os.path.dirname(old) or home_dir(), new)
        return "rename", "%s|%s" % (old, new)
    m = re.search(r"(?:把|将)?(.+?)(?:复制到|拷贝到|复制一份到)(.+)$", core)
    if m:
        src = _extract_path(m.group(1)) or _clean_target(m.group(1))
        dst_raw = _clean_target(m.group(2))
        dst = _extract_path(m.group(2)) or (
            _natural_dir(dst_raw) if any(k in dst_raw for k, _ in
                                         _NATURAL_DIRS) else
            os.path.join(home_dir(), dst_raw))
        return "copy-file", "%s|%s" % (src, dst)
    if any(k in core for k in ("解压", "解压缩")):
        return "unzip", _extract_path(t) or ""
    if any(k in core for k in ("压缩", "打包成zip", "打成zip", "zip一下")):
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
                               "sha512")) and _extract_path(t):
        algo = next((a for a in ("md5", "sha1", "sha512", "sha256")
                     if a in low), "")
        return "file-hash", _extract_path(t) + ("|" + algo if algo else "")
    if any(k in core for k in ("所在文件夹", "在哪个文件夹", "定位文件",
                               "文件夹中显示", "打开所在位置", "定位一下")):
        return "reveal", _extract_path(t) or ""
    if any(k in core for k in ("删除文件", "删掉", "删了", "永久删除",
                               "把文件删")) or \
            (re.search(r"删", core) and _extract_path(t)):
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
                               "文件夹大小", "多大空间", "占了多少")):
        p = _extract_path(t)
        return "dir-size", p or _natural_dir(core)
    # 发文件到手机 / 我要某文件
    if any(k in core for k in ("发到手机", "传到手机", "发送到手机",
                               "传给手机", "发给我", "传给我", "发过来",
                               "传过来", "发我", "传我", "发文件")):
        return "file-get", _extract_path(t) or ""
    if re.match(r"^(我要|给我|拿一下|取一下)", core) and _extract_path(t):
        return "file-get", _extract_path(t)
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
    # 列文件（桌面文件先于截屏；查看桌面是截屏在下面）
    if not core.startswith(("打开", "启动")) and any(
            k in core for k in ("桌面文件", "桌面有什么", "桌面上有什么",
                               "下载里有什么", "下载文件夹", "文档里有什么",
                               "图片里有什么", "列一下", "列出", "文件列表",
                               "有哪些文件", "文件夹里有什么", "看看文件",
                               "显示文件", "浏览文件", "有什么文件")):
        return "list", _natural_dir(core)
    if any(k in core for k in ("截屏", "截图", "截个图", "桌面截图",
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
        if target in ("浏览器", ""):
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


_NATURAL_HELP = (
    "这句我没听懂，没执行。可以这样说：看下电脑状态、电脑在吗、"
    "列一下桌面文件、截屏、看进程、磁盘、电量、网络、WiFi、开机多久、"
    "打开微信/记事本、打开浏览器、搜一下关键词、找文件报告、"
    "把桌面上的a.txt发到手机、下载网址、音量调大/静音、亮度调暗、"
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
    parts = [x.strip(" ，,。") for x in re.split(
        r"[；;\n]|，?再|，?然后|，?并且|，?顺便|，?还有|，?接着|，?同时",
        t) if x.strip(" ，,。")]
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
            ok, res = execute(item[0], item[1], confirmed)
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
    except subprocess.TimeoutExpired:
        ok, result = False, "执行超时，已停止（%s）" % kind
    except Exception as e:
        ok, result = False, "执行失败（%s）：%s" % (kind, e)
    # 日志只记类型和成败：命令原文可能带密码/令牌，不落盘
    log("execute %s -> %s" % (kind, "ok" if ok else "fail"))
    return ok, result


def _execute_inner(kind, text, confirmed):
    if kind == "ping":
        return True, "电脑在线：%s（电脑端 v%s）" % (platform.node(), PC_VERSION)
    if kind == "capabilities":
        return True, json.dumps(
            {"version": PC_VERSION, "platform": platform.platform(),
             "node": platform.node(), "capabilities": capabilities(),
             "protocol": ap2_protocol.PROTOCOL_VERSION,
             "routes": ap2_protocol.PROTOCOL["routes"],
             "batch_max": BATCH_MAX, "result_max": RESULT_MAX,
             "confirm_required": sorted(CONFIRM_REQUIRED)},
            ensure_ascii=False)
    if kind == "batch":
        # 手机端一次发多件（防失控顶 BATCH_MAX=200 件，
        # 不是件数限制；传输另有技术顶：云端队列文本
        # 4000 字/打洞约 55000 字/局域网 4MB，超了手机端
        # 明说未发送不截断）：text 是 JSON 数组
        # [{"kind":"status","text":""},...]，逐件执行、逐件过确认闸门，
        # 一件失败不拖后面的；确认类没带 confirmed 的那件单独拒绝。
        try:
            items = json.loads(text or "[]")
        except Exception:
            return False, "batch 格式不对：text 要是 JSON 数组"
        if not isinstance(items, list) or not items:
            return False, "batch 是空的，未执行"
        if len(items) > BATCH_MAX:
            return False, ("batch 这次 %d 件超过防失控顶 %d 件，"
                           "整批未执行，拆成几批接着发即可" % (
                               len(items), BATCH_MAX))
        lines, ok_count = [], 0
        # 件数多时每件回执缩短，保全部件都进 RESULT_MAX
        # 结果不被尾部截断吞掉（单件全文可单独再查）
        per_item = max(40, min(600, 7000 // max(len(items), 1)))
        for i, it in enumerate(items, 1):
            if not isinstance(it, dict):
                lines.append("%d. ✕ 格式不对" % i)
                continue
            k = str(it.get("kind") or "").strip()
            if k == "batch":
                lines.append("%d. ✕ batch 里不能套 batch" % i)
                continue
            ok, res = execute(k, str(it.get("text") or ""),
                              bool(it.get("confirmed")))
            ok_count += 1 if ok else 0
            body = str(res)
            if len(body) > per_item:
                body = body[:per_item] + "…（已截断）"
            lines.append("%d. %s %s：%s" % (i, "✓" if ok else "✕", k,
                                            body))
        return ok_count == len(items), (
            "batch 共 %d 件，成功 %d 件\n" % (len(items), ok_count)
            + "\n".join(lines))
    if kind == "help":
        return True, HELP_TEXT
    if kind == "status":
        try:
            free = human_size(shutil.disk_usage(home_dir()).free)
        except Exception:
            free = "?"
        return True, "%s %s，用户目录 %s，磁盘剩 %s，电脑端 v%s" % (
            platform.node(), platform.platform(), home_dir(), free,
            PC_VERSION)
    if kind == "list":
        path = text.strip() or home_dir()
        try:
            names = sorted(os.listdir(path))
            shown = [n + ("/" if os.path.isdir(os.path.join(path, n)) else "")
                     for n in names[:200]]
            note = ("\n（共 %d 项，只列前 200）" % len(names)
                    if len(names) > 200 else "")
            return True, path + "\n" + "\n".join(shown) + note
        except Exception as e:
            return False, "列不了文件：" + str(e)
    if kind == "file-get":
        path = text.strip()
        if os.path.isdir(path):
            return False, "这是文件夹，file-get 只传单个文件（文件夹先 zip）"
        if not os.path.isfile(path):
            return False, "文件不存在：" + path
        if os.path.getsize(path) > FILE_GET_MAX:
            return False, "文件太大（%s），远程只传 %s 内小文件" % (
                human_size(os.path.getsize(path)), human_size(FILE_GET_MAX))
        with open(path, "rb") as f:
            return True, base64.b64encode(f.read()).decode()
    if kind == "open":
        target = text.strip()
        if not target:
            return False, "说清打开什么（文件/文件夹/网址/程序）"
        if target.startswith(("http://", "https://")):
            import webbrowser
            if not webbrowser.open(target):
                return False, "电脑浏览器没打开：" + target
        elif os.path.exists(os.path.expanduser(target)):
            target = os.path.expanduser(target)
            if IS_WIN:
                os.startfile(target)
            elif IS_MAC:
                proc = subprocess.Popen(["open", target])
                try:
                    rc = proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    return True, "已请求电脑打开（未确认窗口已显示）：" + target
                if rc != 0:
                    return False, "电脑打开失败（退出码 %s）：" % rc + target
            else:
                if not shutil.which("xdg-open"):
                    return False, ("这台 Linux 没装 xdg-open，"
                                   "打不开文件/文件夹：" + target)
                proc = subprocess.Popen(["xdg-open", target])
                try:
                    rc = proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    return True, "已请求电脑打开（未确认窗口已显示）：" + target
                if rc != 0:
                    return False, "电脑打开失败（退出码 %s）：" % rc + target
        elif shutil.which(target):
            proc = subprocess.Popen([target], cwd=home_dir())
            try:
                rc = proc.wait(timeout=1)
            except subprocess.TimeoutExpired:
                return True, "电脑已启动程序（仍在运行）：" + target
            if rc != 0:
                return False, "程序启动后退出（退出码 %s）：" % rc + target
        else:
            return False, "电脑上找不到：%s（路径或程序名不对）" % target
        return True, "已请求电脑打开：" + target
    if kind == "clipboard-get":
        if IS_WIN:
            rc, out = run_ps("Get-Clipboard")
            if rc != 0:
                return False, ("读剪贴板失败（PowerShell 退出码 %s）：%s"
                               % (rc, out.strip()[:200]))
            return True, _clip_text(out)
        if IS_MAC:
            rc, out = run_cmd(["pbpaste"])
            if rc != 0:
                return False, "读剪贴板失败：" + out.strip()[:200]
            return True, _clip_text(out)
        for cmd in (["wl-paste"], ["xclip", "-selection", "clipboard", "-o"],
                    ["xsel", "--clipboard", "--output"]):
            if shutil.which(cmd[0]):
                rc, out = run_cmd(cmd)
                if rc != 0:
                    return False, ("读剪贴板失败（里面可能是图片，"
                                   "用 clipboard-image 取）")
                return True, _clip_text(out)
        return False, "这台 Linux 没装 xclip/xsel/wl-clipboard，读不了剪贴板"
    if kind == "clipboard-set":
        clear = text.strip().lower() == "clear"
        if not text:
            return False, "剪贴板文本是空的（想清空发 clear）"
        payload = "" if clear else text
        done = "已清空电脑剪贴板" if clear else "已写入电脑剪贴板"
        if IS_WIN:
            if clear:
                rc, out = run_ps(
                    "Add-Type -AssemblyName System.Windows.Forms;"
                    "[System.Windows.Forms.Clipboard]::Clear()",
                    sta=True)
            else:
                rc, out = run_ps("Set-Clipboard -Value $input",
                                 input_text=payload)
            if rc != 0:
                return False, ("写剪贴板失败（PowerShell 退出码 %s）：%s"
                               % (rc, out.strip()[:200]))
            return True, done
        if IS_MAC:
            rc, out = run_cmd(["pbcopy"], input_text=payload)
            return rc == 0, (done if rc == 0
                             else "写剪贴板失败：" + out.strip()[:200])
        for cmd in (["wl-copy"], ["xclip", "-selection", "clipboard"],
                    ["xsel", "--clipboard", "--input"]):
            if shutil.which(cmd[0]):
                rc, out = run_cmd(cmd, input_text=payload)
                return rc == 0, (done if rc == 0
                                 else "写剪贴板失败：" + out.strip()[:200])
        return False, "这台 Linux 没装 xclip/xsel/wl-clipboard，写不了剪贴板"
    if kind == "processes":
        return _do_processes(text)
    if kind == "screenshot":
        try:
            from PIL import ImageGrab
        except ImportError:
            return False, "电脑没装 Pillow，截不了屏：pip install Pillow"
        path = unique_path(os.path.join(
            recv_dir(), "电脑截屏-%s.jpg" % time.strftime("%m%d-%H%M%S")))
        try:
            img = ImageGrab.grab().convert("RGB")
        except Exception as e:
            return False, "截屏失败（无图形桌面或系统不允许）：" + str(e)[:150]
        img.thumbnail((1280, 1280))
        img.save(path, quality=70)
        return True, "电脑截屏已存：%s（%s）" % (
            path, human_size(os.path.getsize(path)))
    if kind == "download":
        url = text.strip()
        if not url.startswith(("http://", "https://")):
            return False, "给电脑一个 http/https 下载地址"
        try:
            _validate_download_url(url)
        except ValueError as e:
            return False, "电脑下载已拒绝：%s，未下载" % e
        name = os.path.basename(urlparse(url).path) or "ap2-download"
        name = re.sub(r"[\x00-\x1f]", "_", name).strip(" .")
        if not name:
            name = "ap2-download"
        dest_dir = recv_dir()
        used = sum(os.path.getsize(os.path.join(dest_dir, f))
                   for f in os.listdir(dest_dir)
                   if os.path.isfile(os.path.join(dest_dir, f)))
        if used >= 500_000_000:
            return False, "接收目录已满（配额 500MB），先清理旧文件，未下载"
        path = unique_path(os.path.join(dest_dir, name))
        tmp = os.path.join(dest_dir, ".download-%s.tmp"
                           % secrets.token_hex(8))
        req = urllib.request.Request(url, headers={"User-Agent": "AP2-PC"})
        opener = urllib.request.build_opener(_DownloadRedirectHandler())
        total = 0
        try:
            with opener.open(req, timeout=30) as r, \
                    open(tmp, "wb") as f:
                while True:
                    chunk = r.read(1024 * 256)
                    if not chunk:
                        break
                    total += len(chunk)
                    if total > DOWNLOAD_MAX or \
                            used + total > 500_000_000:
                        f.close()
                        os.remove(tmp)
                        return False, "文件太大（超过上限/配额），已停止下载"
                    f.write(chunk)
            os.replace(tmp, path)
        except Exception as e:
            if os.path.exists(tmp):
                os.remove(tmp)
            return False, "电脑下载失败（已删半截文件）：" + str(e)
        return True, "电脑已下载到 %s（%s）" % (path, human_size(total))
    if kind == "file-put":
        # text = 文件名|base64（小文件）
        if "|" not in text:
            return False, "发法：文件名|base64"
        name, b64 = text.split("|", 1)
        if len(b64) > FILE_PUT_MAX * 4 // 3 + 1024:
            return False, "文件太大，远程只传 %s 内小文件" % human_size(
                FILE_PUT_MAX)
        try:
            data = base64.b64decode(b64, validate=True)
        except Exception:
            return False, "base64 内容不对"
        if len(data) > FILE_PUT_MAX:
            return False, "文件太大，远程只传 %s 内小文件" % human_size(FILE_PUT_MAX)
        path = unique_path(os.path.join(
            recv_dir(), os.path.basename(name) or "ap2-file"))
        with open(path, "wb") as f:
            f.write(data)
        return True, "电脑已收到 " + path
    if kind in ("lock", "sleep"):
        if IS_WIN:
            if kind == "lock":
                # 锁屏命令很快返回，等结果看退出码，别假报已锁
                rc, out = run_cmd(
                    ["rundll32.exe", "user32.dll,LockWorkStation"],
                    timeout=10)
                return rc == 0, ("电脑已锁屏" if rc == 0 else
                                 "锁屏失败（退出码 %s）：%s"
                                 % (rc, out.strip()[:200]))
            # 睡眠命令要等唤醒才返回，只能发出不等结果，文案明说未确认
            subprocess.Popen(
                "rundll32.exe powrprof.dll,SetSuspendState 0,1,0",
                shell=True)
            return True, "已请求电脑睡眠（未确认已睡着）"
        if IS_MAC:
            if kind == "lock":
                rc, out = run_cmd(["osascript", "-e",
                                   "tell application \"System Events\" to "
                                   "keystroke \"q\" using {control down, "
                                   "command down}"])
            else:
                rc, out = run_cmd(["pmset", "sleepnow"])
            return rc == 0, ("电脑已%s" % ("锁屏" if kind == "lock" else "睡眠")
                             if rc == 0 else "执行失败：" + out.strip()[:200])
        cmd = (["loginctl", "lock-session"] if kind == "lock"
               else ["systemctl", "suspend"])
        if shutil.which(cmd[0]):
            rc, out = run_cmd(cmd)
            return rc == 0, ("电脑已%s" % ("锁屏" if kind == "lock" else "睡眠")
                             if rc == 0 else "执行失败：" + out.strip()[:200])
        return False, "这台电脑系统不支持远程锁屏/睡眠"
    if kind == "volume":
        return _do_volume(text)
    if kind == "media":
        return _do_media(text)
    if kind == "notify":
        return _do_notify(text)
    if kind == "type-text":
        return _do_type_text(text)
    if kind == "key":
        return _do_key(text)
    if kind == "mouse":
        return _do_mouse(text)
    if kind == "window-list":
        return _do_window_list()
    if kind == "kill-process":
        return _do_kill_process(text)
    if kind == "disk":
        return _do_disk()
    if kind == "battery":
        return _do_battery()
    if kind == "network":
        return _do_network()
    if kind == "uptime":
        return _do_uptime()
    if kind in ("shutdown", "restart", "shutdown-cancel"):
        return _do_power(kind)
    if kind == "file-search":
        return _do_file_search(text)
    if kind == "zip":
        return _do_zip(text)
    if kind == "unzip":
        return _do_unzip(text)
    if kind == "mkdir":
        return _do_mkdir(text)
    if kind == "rename":
        return _do_rename(text)
    if kind == "delete-file":
        return _do_delete_file(text)
    if kind == "wake":
        return _do_wake(text)
    if kind == "sysinfo":
        return _do_sysinfo()
    if kind == "file-hash":
        return _do_file_hash(text)
    if kind == "dir-size":
        return _do_dir_size(text)
    if kind == "recent-files":
        return _do_recent_files(text)
    if kind == "net-ping":
        return _do_net_ping(text)
    if kind == "process-info":
        return _do_process_info(text)
    if kind == "services":
        return _do_services(text)
    if kind == "service-control":
        return _do_service_control(text)
    if kind == "clipboard-image":
        return _do_clipboard_image(text)
    if kind == "wifi":
        return _do_wifi()
    if kind == "brightness":
        return _do_brightness(text)
    if kind == "copy-file":
        return _do_copy_file(text)
    if kind == "trash-file":
        return _do_trash_file(text)
    if kind == "reveal":
        return _do_reveal(text)
    if kind == "ui-tree":
        return _do_ui_tree(text)
    if kind == "ui-click":
        return _do_ui_click(text)
    if kind == "ui-set-text":
        return _do_ui_set_text(text)
    if kind == "ui-read":
        return _do_ui_read(text)
    if kind == "browser-open":
        return _do_browser_open(text)
    if kind == "browser-search":
        return _do_browser_search(text)
    if kind == "browser-fetch":
        return _do_browser_fetch(text)
    if kind == "voice-command":
        return _do_voice_command(text, confirmed)
    if kind == "voice-wake-status":
        return _do_voice_wake_status()
    if kind == "screenshot-translate":
        return _do_screenshot_translate(text)
    if kind == "memory-put":
        return _do_memory_put(text)
    if kind in ("memory-get", "memory-list"):
        return _do_memory_get(text)
    if kind == "plugin-list":
        return _do_plugin_list(text)
    if kind == "plugin-run":
        return _do_plugin_run(text, confirmed)
    if kind == "model-config-export":
        return _do_model_config_export(text)
    if kind == "model-config-import":
        return _do_model_config_import(text)
    if kind == "voice-call-start":
        return _do_voice_call("start", text)
    if kind == "voice-call-stop":
        return _do_voice_call("stop", text)
    if kind == "voice-call-status":
        return _do_voice_call("status", text)
    if kind == "voice-speak":
        _call_state["turns"] += 1
        return _do_voice_speak(text)
    if kind == "clash":
        return _do_clash(text)
    if kind == "shell":
        if not text.strip():
            return False, "命令是空的"
        natural = _do_natural(text, confirmed)
        if natural is not None:
            return natural
        for _p in ("执行命令","运行命令","shell:","shell：","cmd:","cmd：","命令:","命令："):
            if text.strip().lower().startswith(_p):
                text = text.strip()[len(_p):].strip(" ：:")
                break
        shell_max = ap2_protocol.CONSTANTS["shell_text_max"]
        if len(text) > shell_max:
            return False, "命令太长（超过 %d 字），未执行" % shell_max
        if any(d in text.lower() for d in DANGEROUS) and not confirmed:
            return False, "危险命令未在 AP2 确认，已拒绝执行"
        rc, out = run_cmd(text, shell=True, timeout=SHELL_TIMEOUT)
        out = out.strip()
        if len(out) > OUTPUT_MAX:
            out = out[:OUTPUT_MAX - 100] + (
                "\n…（输出太长已截断，共 %d 字）" % len(out))
        return rc == 0, out or ("退出码 %s" % rc)
    return False, "不认识的命令类型：" + kind + "（发 help 看全部）"





# ---------- 遥控后台：局域网/打洞/云端队列（界面模式自动起） ----------
REMOTE_STATUS = {"lan": "未启动", "cloud": "未启动", "pair_code": "",
                 "ips": [], "cloud_url": "", "screen_last_request": 0.0}

_remote_started = False

def load_remote_config_gui():
    """界面模式读遥控配置：已有完整配置照用；没有就生成连接码+密钥
    只开局域网直连，不弹命令行问答卡住界面。云端中转需 repo/token，
    没填时如实显示未配，不假报连通。"""
    global CFG, SECRET
    cfg = {}
    if os.path.exists(CONFIG):
        try:
            with open(CONFIG, encoding="utf-8") as f:
                cfg = json.load(f)
            if not isinstance(cfg, dict):
                cfg = {}
        except Exception:
            cfg = {}
    changed = False
    if not cfg.get("secret"):
        cfg["secret"] = base64.urlsafe_b64encode(
            secrets.token_bytes(24)).decode().rstrip("=")
        changed = True
    # 没码或旧短码偏弱：自动升级 16 位强码，手机端同步改
    if is_weak_pair_code(cfg.get("pair_code")):
        cfg["pair_code"] = new_pair_code()
        cfg["pair_code_rotated_at"] = int(time.time())
        changed = True
    cfg.setdefault("provider", "github")
    cfg.setdefault("allow_phone_control", True)
    cfg.setdefault("allow_screen_view", True)
    cfg.setdefault("repo", "")
    cfg.setdefault("token", "")
    if "/" in str(cfg.get("repo") or ""):
        cfg["account"] = cfg["repo"].split("/")[0]
    if changed:
        try:
            _save_config(cfg)
        except Exception:
            pass
    CFG = cfg
    SECRET = cfg.get("secret", "")
    REMOTE_STATUS["pair_code"] = cfg.get("pair_code", "")
    REMOTE_STATUS["cloud_url"] = codespace_public_url()
    return cfg

def _cloud_loop():
    done, results_cache = set(), {}
    fail_streak, last_hb_push, busy_until = 0, 0.0, 0.0
    while True:
        try:
            queue, sha = fetch_queue()
            hb_due = time.time() - last_hb_push >= 60
            if hb_due:
                hb = {"id": "pc-heartbeat", "type": "heartbeat",
                      "result": platform.node(), "status": "已回传",
                      "at": int(time.time() * 1000), "version": PC_VERSION,
                      "platform": platform.platform(),
                      "capabilities": capabilities(),
                      "confirm_required": sorted(CONFIRM_REQUIRED)}
                queue = merge(queue, [hb])
            changed, acted = hb_due, False
            for item in queue:
                if item.get("type") != "pc":
                    continue
                iid = item.get("id")
                if iid in results_cache and item.get("status") == "待电脑处理":
                    item["status"], item["result"] = results_cache[iid]
                    changed = True
                    continue
                if iid in done or item.get("status") != "待电脑处理":
                    done.add(iid)
                    continue
                expires = item.get("expiresAt") or 0
                if expires and int(time.time() * 1000) > expires:
                    item["status"], item["result"] = "执行失败", "命令已过期，未执行"
                    done.add(iid)
                    results_cache[iid] = (item["status"], item["result"])
                    changed = True
                    continue
                kind, text = item.get("kind", ""), item.get("text", "")
                try:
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
                            for _ in range(5):
                                UDP.sendto(b"AP2PUNCH", (host, int(port)))
                                time.sleep(0.3)
                        item["status"] = "已执行"
                        item["result"] = "已回公网地址" if mine else "打洞失败走云端"
                    else:
                        ok, result = execute(kind, text, bool(item.get("confirmed")))
                        item["status"] = "已执行" if ok else "执行失败"
                        if len(result) > RESULT_MAX:
                            result = result[:RESULT_MAX - 100] + (
                                "\n…（结果太长已截断，共 %d 字）" % len(result))
                        item["result"] = result
                except Exception as e:
                    item["status"] = "执行失败"
                    item["result"] = "电脑端执行出错：" + str(e)
                    log("task %s failed: %s" % (kind, e))
                done.add(iid)
                results_cache[iid] = (item["status"], item["result"])
                if len(results_cache) > 100:
                    results_cache.pop(next(iter(results_cache)))
                changed, acted = True, True
            if changed:
                push_queue(queue, sha)
                if hb_due:
                    last_hb_push = time.time()
            live_ids = {i.get("id") for i in queue}
            done.intersection_update(live_ids | set(results_cache))
            fail_streak = 0
            if acted:
                busy_until = time.time() + 60
            time.sleep(1 if time.time() < busy_until else 2)
        except Exception as e:
            fail_streak += 1
            wait = min(60, 5 * (2 ** min(fail_streak - 1, 4)))
            log("sync failed #%d, retry in %ds: %s" % (fail_streak, wait, e))
            time.sleep(wait)

def start_remote_background():
    """界面模式启动遥控：局域网直连+打洞必起；云端中转配齐才起。"""
    global _remote_started
    if _remote_started:
        return REMOTE_STATUS
    _remote_started = True
    try:
        load_remote_config_gui()
    except Exception as e:
        REMOTE_STATUS["lan"] = "配置读取失败：" + str(e)
        return REMOTE_STATUS
    log("ap2_pc v%s gui start, node=%s" % (PC_VERSION, platform.node()))
    try:
        threading.Thread(target=udp_server, daemon=True).start()
    except Exception as e:
        log("udp start failed: %s" % e)
    try:
        lan = LanServer(("0.0.0.0", LAN_PORT), LanHandler)
        threading.Thread(target=lan.serve_forever, daemon=True).start()
        REMOTE_STATUS["ips"] = lan_ips()
        REMOTE_STATUS["lan"] = "已开（端口 %d）" % LAN_PORT
    except Exception as e:
        REMOTE_STATUS["lan"] = "没开起来：" + str(e)
        log("lan bind failed: %s" % e)
    if CFG.get("repo") and CFG.get("token") and SECRET and AESGCM is not None:
        threading.Thread(target=_cloud_loop, daemon=True).start()
        REMOTE_STATUS["cloud"] = "已开（出门也能远程）"
    elif AESGCM is None:
        REMOTE_STATUS["cloud"] = "缺 cryptography 库，云端中转未开"
    else:
        REMOTE_STATUS["cloud"] = "未配中转仓库/令牌，只走局域网"
    return REMOTE_STATUS

def clash_manager():
    global _clash_mgr
    if clash_pc is None:
        return None
    if _clash_mgr is None:
        _clash_mgr = clash_pc.ClashManager(data_dir=DATA_DIR)
    return _clash_mgr


def remote_main():
    global CFG, SECRET
    # Clash 本机命令：不依赖配对/中转，电脑端运行中也能用
    if "--clash" in sys.argv[1:]:
        if clash_pc is None:
            print("缺 clash_pc.py 模块，Clash 用不了，更新电脑端程序。")
            return 1
        # 数据目录与主程序一致（打包后在用户目录），订阅只存本机
        return clash_pc.cli(sys.argv[1:], data_dir=DATA_DIR)
    # 轮换命令：电脑端运行中先关掉再轮换，避免两份配置打架
    if "--rotate-pair-code" in sys.argv[1:] or \
            "--rotate-secret" in sys.argv[1:]:
        if not acquire_single_instance():
            print("AP2 电脑端正在运行，先关掉它再轮换密钥。")
            return 1
        if "--rotate-pair-code" in sys.argv[1:]:
            return rotate_pair_code()
        return rotate_secret()
    if not acquire_single_instance():
        print("AP2 电脑端已在运行，不要开第二个。")
        return 1
    if AESGCM is None:
        print("缺 cryptography 库，先运行：pip install cryptography")
        print("（可选：pip install Pillow qrcode，截屏和配对二维码用）")
        return 1
    CFG = load_config()
    SECRET = CFG["secret"]
    log("ap2_pc v%s start, node=%s" % (PC_VERSION, platform.node()))
    if len(str(CFG.get("pair_code") or "")) < PAIR_CODE_MIN:
        print("提醒：没设局域网连接码（至少6位），局域网直连已关闭，"
              "只走云端中转。想开就运行 --rotate-pair-code 生成新码，"
              "AP2 填同一个。")
    elif is_weak_pair_code(CFG.get("pair_code")):
        print("提醒：局域网连接码偏弱（旧短码）。关掉电脑端运行 "
              "--rotate-pair-code 换 16 位新码，手机端同步改，"
              "旧码立刻失效。")
    threading.Thread(target=udp_server, daemon=True).start()
    try:
        lan = LanServer(("0.0.0.0", LAN_PORT), LanHandler)
        threading.Thread(target=lan.serve_forever, daemon=True).start()
        ips = lan_ips()
        if ips:
            print("局域网直连已开：%s（AP2 扫码或手填这个地址）"
                  % "、".join("%s:%d" % (i, LAN_PORT) for i in ips))
            if len(str(CFG.get("pair_code") or "")) >= PAIR_CODE_MIN:
                show_lan_qr(ips[0], CFG["pair_code"])
        else:
            print("局域网直连已开，但没取到本机 IP，AP2 里手填电脑 IP:%d"
                  % LAN_PORT)
    except Exception as e:
        print("局域网服务没开起来（不影响云端远程）：", e)
        log("lan bind failed: %s" % e)
    print("AP2 电脑端 v%s 运行中，出门在外也能远程操控。关窗口即停止。"
          % PC_VERSION)
    print("手机配对：AP 设备空间→连接电脑→扫码，或复制配对信息粘贴到本窗口；"
          "同 WiFi 走局域网最快，不同网自动走云端中转。")
    done = set()
    results_cache = {}  # id -> (status, result)：上传失败重试时不重复执行
    fail_streak = 0
    last_hb_push = 0.0
    busy_until = 0.0  # 刚执行过命令后 60 秒快轮询，连发指令不等
    while True:
        try:
            queue, sha = fetch_queue()
            hb_due = time.time() - last_hb_push >= 60
            if hb_due:  # 心跳只在到期时构建，免每轮白算 capabilities
                hb = {"id": "pc-heartbeat", "type": "heartbeat",
                      "result": platform.node(), "status": "已回传",
                      "at": int(time.time() * 1000),
                      "version": PC_VERSION,
                      "platform": platform.platform(),
                      "capabilities": capabilities(),
                      "confirm_required": sorted(CONFIRM_REQUIRED)}
                queue = merge(queue, [hb])
            changed = hb_due
            acted = False  # 本轮真处理了命令（区别于纯心跳）
            for item in queue:
                if item.get("type") != "pc":
                    continue
                iid = item.get("id")
                if iid in results_cache and item.get("status") == "待电脑处理":
                    item["status"], item["result"] = results_cache[iid]
                    changed = True  # 不标 changed 要等下次心跳才回传（≤60秒）
                    continue
                if iid in done or item.get("status") != "待电脑处理":
                    done.add(iid)
                    continue
                # 过期命令不执行：手机等不到回执已报未确认，
                # 电脑几小时后开机不能把旧命令（删文件/关机）悄悄跑了
                expires = item.get("expiresAt") or 0
                if expires and int(time.time() * 1000) > expires:
                    item["status"] = "执行失败"
                    item["result"] = "命令已过期，未执行"
                    done.add(iid)
                    results_cache[iid] = (item["status"], item["result"])
                    changed = True  # 同上：过期结果及时回传，别等心跳
                    continue
                kind, text = item.get("kind", ""), item.get("text", "")
                try:
                    if kind == "p2p-offer":
                        try:
                            mine = stun_endpoint()
                        except Exception:
                            mine = ""
                        if mine:
                            queue = merge(queue, [{
                                "id": "p2p-answer", "type": "p2p",
                                "text": mine,
                                "at": int(time.time() * 1000)}])
                            host, port = text.rsplit(":", 1)
                            for _ in range(5):  # 同时打洞
                                UDP.sendto(b"AP2PUNCH", (host, int(port)))
                                time.sleep(0.3)
                        item["status"] = "已执行"
                        item["result"] = ("已回公网地址" if mine
                                          else "打洞失败走云端")
                    else:
                        ok, result = execute(
                            kind, text, bool(item.get("confirmed")))
                        item["status"] = "已执行" if ok else "执行失败"
                        if len(result) > RESULT_MAX:
                            result = result[:RESULT_MAX - 100] + (
                                "\n…（结果太长已截断，共 %d 字）"
                                % len(result))
                        item["result"] = result
                        print("执行", kind, "->", item["status"])  # 原文不打印，防密码令牌上屏
                except Exception as e:  # 单任务异常不拖死主循环
                    item["status"] = "执行失败"
                    item["result"] = "电脑端执行出错：" + str(e)
                    log("task %s failed: %s" % (kind, e))
                done.add(iid)
                results_cache[iid] = (item["status"], item["result"])
                if len(results_cache) > 100:
                    results_cache.pop(next(iter(results_cache)))
                changed = True
                acted = True
            if changed:
                push_queue(queue, sha)
                if hb_due:
                    last_hb_push = time.time()
            # done 集合只留队列里还存在的 id，防常驻几个月无限涨
            live_ids = {i.get("id") for i in queue}
            done.intersection_update(live_ids | set(results_cache))
            fail_streak = 0
            if acted:
                busy_until = time.time() + 60
            # 自适应轮询：闲时 2 秒（ETag 304 不计限额），刚干过活
            # 60 秒内 1 秒，连发指令平均等待从原固定 5 秒的 2.5 秒
            # 降到 0.5~1 秒；失败退避不变（下方 5→60 秒）。
            time.sleep(1 if time.time() < busy_until else 2)
        except KeyboardInterrupt:
            print("已停止")
            return 0
        except Exception as e:
            fail_streak += 1
            wait = min(60, 5 * (2 ** min(fail_streak - 1, 4)))
            print("同步失败（第 %d 次），%d 秒后重试：%s"
                  % (fail_streak, wait, e))
            log("sync failed #%d, retry in %ds: %s" % (fail_streak, wait, e))
            time.sleep(wait)



# 界面模块再导出：旧调用方/单测 ap2_pc.PhoneLink 等入口不变。
# 放文件尾导入：ap2_gui 回查本模块核心名时已全部定义。
try:
    from ap2_gui import (MEMORY, PAIR_PORT, PRESETS, PhoneLink,
                         decrypt_secret, encrypt_secret, lan_ip, load_cfg,
                         save_cfg, tool_file_read, tool_file_write,
                         tool_system_info)
except Exception:  # 无界面环境只跑遥控时不拖死核心
    pass


def main():
    _args = sys.argv[1:]
    if "--clash" in _args or "--rotate-pair-code" in _args or \
            "--rotate-secret" in _args or "--remote" in _args:
        return remote_main()
    from ap2_gui import gui_main
    gui_main()
    return 0


if __name__ == "__main__":
    sys.exit(main())
