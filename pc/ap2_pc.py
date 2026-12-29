#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""AP 电脑端入口+遥控执行核心：76 种 kind 分发、局域网/打洞/云端队列、
Clash 管理入口。界面在 ap2_gui.py，具体实现在 ap2_handlers.py，
传输层在 ap2_transport.py，协议真源 protocol.json。"""
import atexit, base64, csv, getpass, hashlib, hmac, ipaddress, json, os, platform
import re, secrets, shutil, signal, socket, subprocess, sys, threading, time
import urllib.request, urllib.error, zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse, parse_qs

import ap2_protocol
import ap2_screen_capture

try:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
except ImportError:
    AESGCM = None

try:
    import clash_pc
except Exception:
    clash_pc = None

VERSION = "2.7"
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
PAIR_CODE_LENGTH = ap2_protocol.CONSTANTS["pair_code_length"]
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


# Keep remote commands available when the display turns off.
# ES_SYSTEM_REQUIRED prevents idle system sleep without requesting display-on.
_ES_CONTINUOUS = 0x80000000
_ES_SYSTEM_REQUIRED = 0x00000001
_remote_awake_enabled = False


def keep_awake_for_remote():
    """Prevent idle sleep while AP is running; allow the monitor to turn off."""
    global _remote_awake_enabled
    if not IS_WIN or _remote_awake_enabled:
        return False
    try:
        import ctypes
        result = ctypes.windll.kernel32.SetThreadExecutionState(
            _ES_CONTINUOUS | _ES_SYSTEM_REQUIRED)
        if not result:
            raise OSError("SetThreadExecutionState returned 0")
        _remote_awake_enabled = True
        def _release():
            try:
                ctypes.windll.kernel32.SetThreadExecutionState(_ES_CONTINUOUS)
            except Exception:
                pass
        atexit.register(_release)
        log("remote keep-awake enabled (display may turn off)")
        return True
    except Exception as exc:
        log("remote keep-awake unavailable: %s" % exc)
        return False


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
        kwargs["creationflags"] = (
            subprocess.CREATE_NEW_PROCESS_GROUP
            | getattr(subprocess, "CREATE_NO_WINDOW", 0))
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
    return "".join(secrets.choice(PAIR_CODE_ALPHABET)
                   for _ in range(PAIR_CODE_LENGTH))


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
    # Contents API 是整文件 CAS 写入：手机端/另一台电脑同时更新队列时，
    # 旧 sha 会收到 409。立即拉最新版本并按 id 合并后重试，避免等下一轮
    # 轮询才补传；最多 3 次，持续冲突则交给外层退避，绝不盲目覆盖。
    pending = json.loads(json.dumps(queue))
    current_sha = sha
    url = ("https://api.github.com/repos/%s/contents/%s"
           % (CFG["repo"], QUEUE_FILE))
    for attempt in range(3):
        body = encrypt(json.dumps(pending, ensure_ascii=False))
        payload = {"message": "AP2 pc queue",
                   "content": base64.b64encode(body.encode()).decode()}
        if current_sha:
            payload["sha"] = current_sha
        code, _ = http("PUT", url, json.dumps(payload).encode(),
                       {"Authorization": "Bearer " + CFG["token"],
                        "Accept": "application/vnd.github+json",
                        "Content-Type": "application/json"})
        if code in (200, 201):
            # PUT 成功后旧 ETag/sha 已失效；下次读取必须拿服务端新版本。
            _queue_cache.update(etag=None, queue=None, sha=None)
            return
        if code != 409:
            raise RuntimeError("GitHub 上传失败 %s" % code)
        # 竞争写入：清空条件缓存强制 GET 最新内容，再合并本机待写结果。
        _queue_cache.update(etag=None, queue=None, sha=None)
        latest, latest_sha = fetch_queue()
        pending = merge(pending, latest)
        current_sha = latest_sha
    raise RuntimeError("GitHub 队列连续发生并发更新，已保留本地结果并等待重试")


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



# ---------- 电脑对话自然语言（拆分模块） ----------
# 在当前全局命名空间执行，保留其对既有 PC handler/配置函数的引用。
_natural_bundle_dir = Path(getattr(sys, "_MEIPASS", BASE))
_natural_source = _natural_bundle_dir / "ap2_natural.py"
exec(compile(_natural_source.read_text(encoding="utf-8"),
             str(_natural_source), "exec"), globals())
del _natural_source


def _execute_inner(kind, text, confirmed):
    if kind == "agent-chat":
        # 设备互连的普通文字走 PC 正式模型与工具代理，不走 shell。
        from ap2_gui import execute_device_chat
        return execute_device_chat(text)
    if kind == "agent-chat-confirm":
        # Phone confirmation consumes a single exact-operation token.
        from ap2_gui import confirm_device_chat
        return confirm_device_chat(text)
    if kind == "agent-chat-cancel":
        # Stop only the phone chat identified by its original requestId.
        from ap2_gui import cancel_device_chat
        return cancel_device_chat(text)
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
        if _is_anaphor_target(path):
            # 无路径/指代词承接上一结果文件（刚截屏/刚下载/最近文件）；
            # 找不到明说要路径+列最近文件，不回空路径「文件不存在：」
            path, _label = _ctx_pick(need_file=True)
            if not path:
                last, _l = _ctx_pick()
                if last and os.path.isdir(last):
                    return False, ("刚才的是文件夹：%s，file-get 只传"
                                   "单个文件（文件夹先 zip）" % last)
                return False, _no_ctx_msg("发")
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
        if _is_anaphor_target(target):
            target, _label = _ctx_pick()
            if not target:
                return False, _no_ctx_msg("打开")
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
        path = unique_path(os.path.join(
            recv_dir(), "电脑截屏-%s.jpg" % time.strftime("%m%d-%H%M%S")))
        try:
            img, _capture_backend = ap2_screen_capture.capture_desktop()
        except Exception as e:
            return False, "截屏失败（无可用桌面采集后端或系统不允许）：" + str(e)[:180]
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
                shell=True,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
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

_cloud_agent_tasks = {}
_cloud_agent_tasks_lock = threading.Lock()


def _run_cloud_agent_chat(request_id, prompt):
    """Run phone AP chat outside the queue poller, then publish one final receipt."""
    try:
        from ap2_gui import execute_device_chat
        ok, result = execute_device_chat(prompt, request_id=request_id)
        result = str(result or "")
        if len(result) > RESULT_MAX:
            result = result[:RESULT_MAX - 100] + (
                "\\n…（结果太长已截断，共 %d 字）" % len(result))
        for attempt in range(4):
            queue, sha = fetch_queue()
            target = next((item for item in queue
                           if item.get("id") == request_id), None)
            if target is None:
                log("agent-chat receipt missing from queue: %s" % request_id)
                return
            if target.get("status") == "已取消":
                log("agent-chat cancelled before receipt publish: %s" % request_id)
                return
            target["status"] = "已执行" if ok else "执行失败"
            target["result"] = result or "电脑 AP 对话已结束，没有返回文字内容。"
            target["at"] = int(time.time() * 1000)
            try:
                push_queue(queue, sha)
                return
            except Exception:
                if attempt == 3:
                    raise
                time.sleep(0.3 * (attempt + 1))
    except Exception as exc:
        log("agent-chat background task %s failed: %s" %
            (request_id, str(exc)[:300]))
    finally:
        with _cloud_agent_tasks_lock:
            _cloud_agent_tasks.pop(request_id, None)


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
                      "protocol": ap2_protocol.PROTOCOL_VERSION,
                      "confirm_required": sorted(CONFIRM_REQUIRED)}
                queue = merge(queue, [hb])
            changed, acted = hb_due, False
            launch_agent_tasks = []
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
                    elif kind == "agent-chat":
                        # Mark immediately, then run outside the queue poller.
                        # Heartbeats and unrelated commands keep flowing while
                        # the model performs multiple tool rounds.
                        item["status"] = "处理中"
                        item["result"] = "电脑 AP 正在处理对话，请稍候"
                        item["at"] = int(time.time() * 1000)
                        with _cloud_agent_tasks_lock:
                            if iid not in _cloud_agent_tasks:
                                launch_agent_tasks.append((iid, text))
                        done.add(iid)
                        changed, acted = True, True
                        continue
                    else:
                        ok, result = execute(kind, text, bool(item.get("confirmed")))
                        item["status"] = "已执行" if ok else "执行失败"
                        result = str(result or "")
                        item["result"] = (
                            result[:RESULT_MAX - 100] +
                            "\\n…（结果太长已截断，共 %d 字）" % len(result)
                            if len(result) > RESULT_MAX else result)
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
            for request_id, prompt in launch_agent_tasks:
                worker = threading.Thread(
                    target=_run_cloud_agent_chat,
                    args=(request_id, prompt), daemon=True,
                    name="ap2-cloud-chat-" + str(request_id)[:8])
                with _cloud_agent_tasks_lock:
                    if request_id not in _cloud_agent_tasks:
                        _cloud_agent_tasks[request_id] = worker
                        worker.start()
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
    keep_awake_for_remote()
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
    keep_awake_for_remote()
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
    print("AP2 电脑端 v%s 运行中，出门在外也能远程操控。关闭窗口隐藏到系统托盘；从托盘菜单退出才会停止。"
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
                      "protocol": ap2_protocol.PROTOCOL_VERSION,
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
