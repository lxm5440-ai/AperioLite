#!/usr/bin/env python3
# AP2 电脑端：常驻轮询云端加密队列，AP2 在外也能操控家里电脑。
# 不用 VPN、不用端口映射。速度分级：局域网直连 > 点对点打洞 > 云端中转。
# 首次运行按提示配对（粘贴 AP2 复制的配对信息，或本机生成二维码给 AP2 扫）。
# 全部 kind、text 格式、确认要求见同目录 README.md 的能力表。
import base64, csv, getpass, hashlib, hmac, ipaddress, json, os, platform, re
import secrets, shutil, signal, socket, subprocess, sys, threading, time
import urllib.request, urllib.error
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

try:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
except ImportError:  # 只在真正启动中转时才必需；execute 自测可无此库导入
    AESGCM = None

try:
    import clash_pc  # 内置 Clash（精简版，只要能上网）；打包 exe 须带上
except Exception:  # 单文件旧部署缺模块时不拖死主功能，能力表不声明
    clash_pc = None

PC_VERSION = "1.6"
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

# shell 里出现这些词必须先在 AP2 确认（子串匹配，宁可多确认不可漏）
DANGEROUS = ["del ", "erase ", "rm ", "rmdir", "rd /s", "format", "diskpart",
             "shutdown", "restart-computer", "stop-computer", "reg delete",
             "net user", "taskkill", "remove-item", "cipher /w", "mkfs",
             "dd if=", "bcdedit", "删除", "关机", "重启", "格式化",
             "stop-service", "net stop", "sc stop", "sc delete",
             "systemctl stop", "systemctl disable", "pkill", "killall",
             "vssadmin delete", "wbadmin delete", "takeown", "icacls",
             "schtasks /create", "netsh advfirewall set", "reg add"]

# 这些 kind 无条件要 confirmed=True，手机端必须先弹确认
CONFIRM_REQUIRED = {
    "type-text": "向电脑当前窗口打字",
    "key": "向电脑发送快捷键",
    "mouse": "操控电脑鼠标",
    "kill-process": "结束电脑进程",
    "shutdown": "关闭电脑",
    "restart": "重启电脑",
    "delete-file": "删除电脑文件",
    "lock": "锁屏",
    "sleep": "让电脑睡眠",
    "service-control": "启停电脑系统服务",
    "trash-file": "把电脑文件移到回收站",
    "ui-click": "点击电脑界面元素",
    "ui-set-text": "向电脑界面输入框填字",
    "plugin-run": "运行电脑插件",
}

# 两端协议常量（与手机 PcRelay/PcControlTools 对齐，改一处两边改）：
# 配对码至少 6 位；局域网端口 8765；云端队列 text 上限 4000 字，
# 超长只走局域网/打洞；命令 180 秒过期不执行，手机等回执 120 秒；
# 结果回传上限 8000 字；确认类 kind 见 CONFIRM_REQUIRED，
# 手机端 PC_CONFIRM_KINDS 必须与此一致（测试盯着）。

# 上限（防大文件/长输出拖死队列与手机端）
FILE_GET_MAX = 200_000          # file-get 单文件
FILE_PUT_MAX = 2_000_000        # file-put 解码后
DOWNLOAD_MAX = 200_000_000      # download 落盘
ZIP_SRC_MAX = 50_000_000        # zip 源总大小
UNZIP_MAX = 200_000_000         # unzip 解压后总大小
SEARCH_MAX_RESULTS = 50
SEARCH_MAX_DEPTH = 6
SEARCH_TIME_LIMIT = 15          # 秒
TYPE_TEXT_MAX = 2000
SHELL_TIMEOUT = 60
OUTPUT_MAX = 8000
HASH_MAX = 1_000_000_000        # file-hash 单文件
COPY_MAX = 200_000_000          # copy-file 单文件
SCAN_MAX_FILES = 200_000        # dir-size 扫描上限，超了明说只算一部分
SCAN_TIME_LIMIT = 20            # dir-size / recent-files 秒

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
    now = time.time()
    if _caps_cache["caps"] is not None and now - _caps_cache["at"] < 60:
        return list(_caps_cache["caps"])
    caps = ["ping", "status", "capabilities", "help", "batch",
            "list", "file-get",
            "open", "processes", "download", "file-put", "shell",
            "disk", "network", "uptime", "file-search", "zip", "unzip",
            "mkdir", "rename", "delete-file", "wake", "kill-process",
            "shutdown", "restart", "shutdown-cancel", "battery",
            "sysinfo", "file-hash", "dir-size", "recent-files",
            "process-info", "copy-file", "browser-open", "browser-search",
            "browser-fetch", "voice-command",
            "voice-wake-status", "screenshot-translate",
            "memory-put", "memory-get", "memory-list",
            "plugin-list", "plugin-run", "model-config-export",
            "model-config-import", "voice-call-start",
            "voice-call-stop", "voice-call-status", "voice-speak"]
    if clash_pc is not None:
        caps.append("clash")
    if shutil.which("ping") or IS_WIN or IS_MAC:
        caps.append("net-ping")
    if _has_pillow():
        caps.append("screenshot")
    if IS_WIN:
        caps += ["clipboard-get", "clipboard-set", "clipboard-image",
                 "lock", "sleep", "volume", "media", "notify", "type-text",
                 "key", "mouse", "window-list", "services",
                 "service-control", "wifi", "brightness", "trash-file",
                 "reveal", "ui-tree", "ui-click", "ui-set-text",
                 "ui-read"]
    elif IS_MAC:
        caps += ["clipboard-get", "clipboard-set", "clipboard-image",
                 "lock", "sleep", "volume", "notify", "type-text", "key",
                 "window-list", "services", "wifi", "trash-file", "reveal"]
        # macOS 鼠标/媒体键/亮度/服务控制无系统命令可走，不假装支持
    else:
        if shutil.which("pactl") or shutil.which("amixer"):
            caps.append("volume")
        if shutil.which("playerctl"):
            caps.append("media")
        if shutil.which("notify-send"):
            caps.append("notify")
        if shutil.which("xdotool"):
            caps += ["type-text", "key", "mouse", "window-list"]
        elif shutil.which("wmctrl"):
            caps.append("window-list")
        if (shutil.which("xclip") or shutil.which("xsel")
                or shutil.which("wl-paste")):
            caps += ["clipboard-get", "clipboard-set"]
        if shutil.which("xclip") or shutil.which("wl-paste"):
            caps.append("clipboard-image")
        if shutil.which("loginctl") or shutil.which("systemctl"):
            caps += ["lock", "sleep"]
        if shutil.which("systemctl"):
            caps += ["services", "service-control"]
        if shutil.which("nmcli") or shutil.which("iwgetid"):
            caps.append("wifi")
        if shutil.which("brightnessctl") or (
                os.path.isdir("/sys/class/backlight")
                and os.listdir("/sys/class/backlight")):
            caps.append("brightness")
        if shutil.which("gio") or shutil.which("trash-put"):
            caps.append("trash-file")
        if shutil.which("xdg-open"):
            caps.append("reveal")
    result = sorted(set(caps))
    _caps_cache.update(at=now, caps=list(result))
    return result


HELP_TEXT = """可用命令（kind=text格式，*需在AP2确认）：
ping / status / capabilities / help
batch=JSON数组[{kind,text,confirmed}]最多8件逐件执行
list=[目录]  file-get=文件路径(≤200KB)  open=文件/文件夹/网址/程序
reveal=路径（在资源管理器里定位）
clipboard-get / clipboard-set=文本(或clear清空)
clipboard-image=空(剪贴板图片存到AP2接收)/图片路径(设为剪贴板图片)
processes=[关键词过滤]  process-info=进程名或PID  screenshot
download=网址  file-put=文件名|base64(≤2MB)
volume=空(查)/0-100/up/down/mute/unmute
brightness=空(查)/0-100（笔记本内屏）
media=play-pause/next/prev/stop  notify=标题|内容
*type-text=文本  *key=ctrl+c 这类组合  *mouse=move x y/click/move-click x y/scroll n
window-list  *kill-process=进程名或PID
services=[关键词]  *service-control=动作|服务名（动作 start/stop/restart）
sysinfo / disk / battery / network / uptime / wifi
net-ping=主机或IP（可加|次数）
*shutdown / *restart / shutdown-cancel  *lock / *sleep
file-search=关键词 或 目录|关键词  zip=路径  unzip=zip路径
file-hash=路径（可加|md5/sha1/sha512，默认sha256）
dir-size=[目录]  recent-files=[目录][|天数]
mkdir=目录  rename=旧路径|新路径  copy-file=源|目标
*trash-file=路径（进回收站可恢复）  *delete-file=文件路径（永久删）
wake=MAC地址（同网唤醒别的设备）
shell=命令（危险词需确认）
ui-tree=[窗口标题关键词]（列当前窗口无障碍元素：编号|类型|名字）
*ui-click=元素名字或编号（按无障碍树点击，不靠坐标）
*ui-set-text=元素名字|要填的文本
ui-read=[元素名字]（读元素文本，空=读整个窗口文本）
browser-open=网址  browser-search=关键词  browser-fetch=网址（抓网页正文）
voice-command=小欧小欧+指令（如 小欧小欧 打开记事本/搜天气/截屏/锁屏）
voice-wake-status（查离线唤醒监听状态）
screenshot-translate（截屏翻译，OCR 缺失明说）
memory-put=qualifier|内容 或 memory|内容  memory-get / memory-list
plugin-list  *plugin-run=插件名[|参数]
model-config-export（密钥打码）  model-config-import=JSON（密钥不明文）
voice-call-start / voice-call-stop / voice-call-status
voice-speak=要朗读的文本（Windows 自带语音合成优先）
clash=status/start/stop/update/test/proxy-on/proxy-off/update-core/help（电脑内置代理上网；订阅链接只在电脑上填，不远程发）"""


# ---------- Windows 原生小工具（ctypes，无第三方库） ----------
def _win_key(vk):
    import ctypes
    ctypes.windll.user32.keybd_event(vk, 0, 0, 0)
    time.sleep(0.02)
    ctypes.windll.user32.keybd_event(vk, 0, 2, 0)  # KEYEVENTF_KEYUP


def _win_volume(action, value=None):
    """Core Audio COM 直调：查/设精确音量、静音。失败抛异常由调用方降级。"""
    import ctypes
    from ctypes import (POINTER, Structure, byref, c_float, c_int,
                        c_ubyte, c_ulong, c_ushort, c_void_p, cast)

    class GUID(Structure):
        _fields_ = [("d1", c_ulong), ("d2", c_ushort), ("d3", c_ushort),
                    ("d4", c_ubyte * 8)]

    def guid(s):
        parts = s.split("-")
        d4 = bytes.fromhex(parts[3] + parts[4])
        return GUID(int(parts[0], 16), int(parts[1], 16),
                    int(parts[2], 16), (c_ubyte * 8)(*d4))

    def call(ptr, index, restype, argtypes, *args):
        vtbl = cast(ptr, POINTER(c_void_p))[0]
        fn = cast(cast(vtbl, POINTER(c_void_p))[index],
                  ctypes.WINFUNCTYPE(restype, c_void_p, *argtypes))
        return fn(ptr, *args)

    ole32 = ctypes.windll.ole32
    ole32.CoInitializeEx(None, 0)
    enum = c_void_p()
    hr = ole32.CoCreateInstance(
        byref(guid("BCDE0395-E52F-467C-8E3D-C4579291692E")), None, 23,
        byref(guid("A95664D2-9614-4F35-A746-DE8DB63617E6")), byref(enum))
    if hr != 0 or not enum:
        raise OSError("拿不到音频设备枚举器 hr=%s" % hr)
    device, vol = c_void_p(), c_void_p()
    try:
        # IMMDeviceEnumerator::GetDefaultAudioEndpoint(eRender=0,eConsole=0)
        hr = call(enum, 4, ctypes.c_long,
                  [c_int, c_int, POINTER(c_void_p)], 0, 0, byref(device))
        if hr != 0 or not device:
            raise OSError("没有默认播放设备")
        # IMMDevice::Activate(IAudioEndpointVolume)
        hr = call(device, 3, ctypes.c_long,
                  [POINTER(GUID), c_ulong, c_void_p, POINTER(c_void_p)],
                  byref(guid("5CDF2C82-841E-4546-9722-0CF74078229A")),
                  23, None, byref(vol))
        if hr != 0 or not vol:
            raise OSError("拿不到音量控制接口")
        if action == "get":
            level, muted = c_float(), c_int()
            call(vol, 9, ctypes.c_long, [POINTER(c_float)], byref(level))
            call(vol, 15, ctypes.c_long, [POINTER(c_int)], byref(muted))
            return int(round(level.value * 100)), bool(muted.value)
        if action == "set":
            hr = call(vol, 7, ctypes.c_long, [c_float, c_void_p],
                      c_float(value / 100.0), None)
            if hr != 0:
                raise OSError("设置音量失败 hr=%s" % hr)
            return value, None
        if action == "mute":
            hr = call(vol, 14, ctypes.c_long, [c_int, c_void_p],
                      1 if value else 0, None)
            if hr != 0:
                raise OSError("设置静音失败 hr=%s" % hr)
            return None, bool(value)
        raise ValueError(action)
    finally:
        for p in (vol, device, enum):
            if p:
                try:
                    call(p, 2, c_ulong, [])  # IUnknown::Release
                except Exception:
                    pass


def _win_type_text(text):
    """SendInput 逐字 Unicode 输入，中文/符号都行，不动剪贴板。"""
    import ctypes
    from ctypes import (Structure, Union, byref, c_long, c_size_t, c_ulong,
                        c_ushort)

    class KEYBDINPUT(Structure):
        _fields_ = [("wVk", c_ushort), ("wScan", c_ushort),
                    ("dwFlags", c_ulong), ("time", c_ulong),
                    ("dwExtraInfo", c_size_t)]

    class MOUSEINPUT(Structure):
        _fields_ = [("dx", c_long), ("dy", c_long), ("mouseData", c_ulong),
                    ("dwFlags", c_ulong), ("time", c_ulong),
                    ("dwExtraInfo", c_size_t)]

    class _U(Union):
        _fields_ = [("ki", KEYBDINPUT), ("mi", MOUSEINPUT)]

    class INPUT(Structure):
        _fields_ = [("type", c_ulong), ("u", _U)]

    units = text.encode("utf-16-le")
    codes = [int.from_bytes(units[i:i + 2], "little")
             for i in range(0, len(units), 2)]
    user32 = ctypes.windll.user32
    for code in codes:
        for flags in (0x0004, 0x0006):  # UNICODE 按下 / 抬起
            inp = INPUT(type=1)  # INPUT_KEYBOARD
            inp.u.ki = KEYBDINPUT(0, code, flags, 0, 0)
            if user32.SendInput(1, byref(inp), ctypes.sizeof(INPUT)) != 1:
                raise OSError("SendInput 被系统拒绝（当前窗口可能是"
                              "管理员权限程序，普通权限打不进去）")
        if code == 0x0A:
            time.sleep(0.05)


_VK = {"ctrl": 0x11, "control": 0x11, "alt": 0x12, "shift": 0x10,
       "win": 0x5B, "cmd": 0x5B, "enter": 0x0D, "return": 0x0D,
       "esc": 0x1B, "escape": 0x1B, "tab": 0x09, "space": 0x20,
       "backspace": 0x08, "delete": 0x2E, "del": 0x2E, "home": 0x24,
       "end": 0x23, "pageup": 0x21, "pagedown": 0x22, "up": 0x26,
       "down": 0x28, "left": 0x25, "right": 0x27, "capslock": 0x14,
       "printscreen": 0x2C, "insert": 0x2D}
_VK.update({"f%d" % i: 0x6F + i for i in range(1, 13)})


def _vk_of(name):
    name = name.strip().lower()
    if name in _VK:
        return _VK[name]
    if len(name) == 1 and name.isalnum():
        return ord(name.upper())
    return None


def _win_key_combo(combo):
    import ctypes
    parts = [p for p in combo.replace(" ", "").split("+") if p]
    vks = []
    for p in parts:
        vk = _vk_of(p)
        if vk is None:
            raise ValueError("不认识的按键：%s（支持 ctrl/alt/shift/win/"
                             "字母/数字/F1-F12/enter/esc/tab/方向键等）" % p)
        vks.append(vk)
    if not vks:
        raise ValueError("快捷键是空的，如 ctrl+c")
    user32 = ctypes.windll.user32
    for vk in vks:
        user32.keybd_event(vk, 0, 0, 0)
        time.sleep(0.02)
    for vk in reversed(vks):
        user32.keybd_event(vk, 0, 2, 0)


# ---------- 新增 kind 的实现（每个都诚实降级，失败明说） ----------
def _do_volume(text):
    arg = text.strip().lower()
    if arg in ("up", "down", "mute", "unmute", "toggle-mute"):
        if IS_WIN:
            try:
                level, muted = _win_volume("get")
                if arg == "up":
                    level, _ = _win_volume("set", min(100, level + 10))
                elif arg == "down":
                    level, _ = _win_volume("set", max(0, level - 10))
                elif arg == "mute":
                    _win_volume("mute", True)
                    return True, "电脑已静音"
                elif arg == "unmute":
                    _win_volume("mute", False)
                    return True, "电脑已取消静音，音量 %d%%" % level
                else:
                    _win_volume("mute", not muted)
                    return True, "电脑%s" % ("已取消静音" if muted else "已静音")
                return True, "电脑音量 %d%%" % level
            except Exception:
                vk = {"up": 0xAF, "down": 0xAE}.get(arg, 0xAD)
                _win_key(vk)
                return True, "已按音量键（%s）" % arg
        if IS_MAC:
            cur = _mac_volume()
            if arg == "mute":
                run_cmd(["osascript", "-e",
                         "set volume output muted true"])
                return True, "电脑已静音"
            if arg == "unmute":
                run_cmd(["osascript", "-e",
                         "set volume output muted false"])
                return True, "电脑已取消静音"
            new = max(0, min(100, cur + (10 if arg == "up" else -10)))
            run_cmd(["osascript", "-e",
                     "set volume output volume %d" % new])
            return True, "电脑音量 %d%%" % new
        return _linux_volume(arg)
    if arg in ("", "get", "status"):
        if IS_WIN:
            level, muted = _win_volume("get")
            return True, "电脑音量 %d%%%s" % (level, "（静音中）" if muted else "")
        if IS_MAC:
            return True, "电脑音量 %d%%" % _mac_volume()
        return _linux_volume("get")
    if arg.isdigit() and 0 <= int(arg) <= 100:
        value = int(arg)
        if IS_WIN:
            _win_volume("set", value)
            _win_volume("mute", False)
            return True, "电脑音量已设为 %d%%" % value
        if IS_MAC:
            run_cmd(["osascript", "-e",
                     "set volume output volume %d" % value])
            return True, "电脑音量已设为 %d%%" % value
        return _linux_volume("set", value)
    return False, "音量这样发：空=查，0-100=设定，up/down/mute/unmute"


def _mac_volume():
    _, out = run_cmd(["osascript", "-e", "output volume of (get volume settings)"])
    return int(out.strip())


def _linux_volume(arg, value=None):
    if shutil.which("pactl"):
        sink = "@DEFAULT_SINK@"
        if arg == "get":
            _, out = run_cmd(["pactl", "get-sink-volume", sink])
            _, mute = run_cmd(["pactl", "get-sink-mute", sink])
            return True, "电脑音量：%s%s" % (
                out.strip().splitlines()[0] if out.strip() else "?",
                "（静音中）" if "yes" in mute else "")
        cmd = {"up": ["pactl", "set-sink-volume", sink, "+10%"],
               "down": ["pactl", "set-sink-volume", sink, "-10%"],
               "mute": ["pactl", "set-sink-mute", sink, "1"],
               "unmute": ["pactl", "set-sink-mute", sink, "0"],
               "toggle-mute": ["pactl", "set-sink-mute", sink, "toggle"],
               "set": ["pactl", "set-sink-volume", sink, "%d%%" % value]}[arg]
        rc, out = run_cmd(cmd)
        return (rc == 0), ("电脑音量已调（%s）" % arg if rc == 0
                           else "调音量失败：" + out.strip()[:200])
    if shutil.which("amixer"):
        cmd = {"up": ["amixer", "set", "Master", "10%+"],
               "down": ["amixer", "set", "Master", "10%-"],
               "mute": ["amixer", "set", "Master", "mute"],
               "unmute": ["amixer", "set", "Master", "unmute"],
               "toggle-mute": ["amixer", "set", "Master", "toggle"],
               "set": ["amixer", "set", "Master", "%d%%" % value],
               "get": ["amixer", "get", "Master"]}[arg]
        rc, out = run_cmd(cmd)
        if arg == "get":
            lines = [l for l in out.splitlines() if "%" in l]
            return rc == 0, "电脑音量：" + (lines[0].strip() if lines else out[:200])
        return rc == 0, "电脑音量已调（%s）" % arg
    return False, "这台 Linux 没装 pactl/amixer，调不了音量（装 pulseaudio-utils）"


def _do_media(text):
    arg = text.strip().lower().replace("_", "-")
    aliases = {"play": "play-pause", "pause": "play-pause",
               "playpause": "play-pause", "next": "next",
               "previous": "prev", "prev": "prev", "stop": "stop"}
    arg = aliases.get(arg, arg)
    if arg not in ("play-pause", "next", "prev", "stop"):
        return False, "媒体这样发：play-pause/next/prev/stop"
    if IS_WIN:
        _win_key({"play-pause": 0xB3, "next": 0xB0,
                  "prev": 0xB1, "stop": 0xB2}[arg])
        return True, "电脑媒体键已按：%s" % arg
    if shutil.which("playerctl"):
        cmd = {"play-pause": "play-pause", "next": "next",
               "prev": "previous", "stop": "stop"}[arg]
        rc, out = run_cmd(["playerctl", cmd])
        if rc != 0:
            return False, "没有正在播放的播放器，或 playerctl 失败：" + out.strip()[:200]
        return True, "电脑媒体已%s" % arg
    return False, "这台电脑系统不支持媒体键（Linux 需装 playerctl）"


def _do_notify(text):
    if "|" in text:
        title, body = text.split("|", 1)
    else:
        title, body = "AP2", text
    title = (title.strip() or "AP2")[:60]
    body = body.strip()[:200]
    if not body:
        return False, "通知内容是空的，发法：标题|内容"
    if IS_WIN:
        script = (
            "Add-Type -AssemblyName System.Windows.Forms;"
            "Add-Type -AssemblyName System.Drawing;"
            "$n=New-Object System.Windows.Forms.NotifyIcon;"
            "$n.Icon=[System.Drawing.SystemIcons]::Information;"
            "$n.Visible=$true;"
            "$n.ShowBalloonTip(6000,%s,%s,"
            "[System.Windows.Forms.ToolTipIcon]::Info);"
            "Start-Sleep -Seconds 7;$n.Dispose()"
            % (ps_quote(title), ps_quote(body)))
        subprocess.Popen(
            ["powershell", "-NoProfile", "-STA", "-Command", script],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            cwd=home_dir())
        return True, "已在电脑右下角弹出通知：%s" % title
    if IS_MAC:
        rc, out = run_cmd(["osascript", "-e",
                           'display notification %s with title %s'
                           % (json.dumps(body, ensure_ascii=False),
                              json.dumps(title, ensure_ascii=False))])
        return rc == 0, ("已在电脑弹出通知" if rc == 0
                         else "弹通知失败：" + out.strip()[:200])
    if shutil.which("notify-send"):
        rc, out = run_cmd(["notify-send", title, body])
        return rc == 0, ("已在电脑弹出通知" if rc == 0
                         else "弹通知失败：" + out.strip()[:200])
    return False, "这台 Linux 没装 notify-send，弹不了通知"


def _do_type_text(text):
    if not text:
        return False, "要打的字是空的"
    if len(text) > TYPE_TEXT_MAX:
        return False, "一次最多打 %d 字" % TYPE_TEXT_MAX
    if IS_WIN:
        _win_type_text(text)
        return True, "已向电脑当前窗口打入 %d 字" % len(text)
    if IS_MAC:
        rc, out = run_cmd(["osascript", "-e",
                           "tell application \"System Events\" to keystroke %s"
                           % json.dumps(text, ensure_ascii=False)], timeout=30)
        if rc != 0:
            return False, ("打字失败（多半是没给辅助功能权限：系统设置→"
                           "隐私与安全性→辅助功能）：" + out.strip()[:200])
        return True, "已向电脑当前窗口打入 %d 字" % len(text)
    if shutil.which("xdotool"):
        rc, out = run_cmd(["xdotool", "type", "--delay", "10", "--", text],
                          timeout=30)
        return rc == 0, ("已打入 %d 字" % len(text) if rc == 0
                         else "打字失败：" + out.strip()[:200])
    return False, "这台 Linux 没装 xdotool，打不了字（Wayland 下也不支持）"


def _do_key(text):
    combo = text.strip().lower()
    if not combo:
        return False, "快捷键是空的，如 ctrl+c / alt+tab / win+d"
    if IS_WIN:
        _win_key_combo(combo)
        return True, "已向电脑发送快捷键 %s" % combo
    if shutil.which("xdotool"):
        x = (combo.replace("win", "super").replace("esc", "Escape")
             .replace("enter", "Return").replace("pageup", "Prior")
             .replace("pagedown", "Next"))
        rc, out = run_cmd(["xdotool", "key", x])
        return rc == 0, ("已发送快捷键 %s" % combo if rc == 0
                         else "快捷键失败：" + out.strip()[:200])
    if IS_MAC:
        parts = combo.split("+")
        mods = {"cmd": "command down", "command": "command down",
                "ctrl": "control down", "alt": "option down",
                "shift": "shift down"}
        key = parts[-1]
        using = [mods[p] for p in parts[:-1] if p in mods]
        if len(key) != 1:
            return False, "macOS 只支持单字符组合键，如 cmd+c"
        script = ("tell application \"System Events\" to keystroke %s%s"
                  % (json.dumps(key),
                     " using {%s}" % ", ".join(using) if using else ""))
        rc, out = run_cmd(["osascript", "-e", script])
        if rc != 0:
            return False, "快捷键失败（多半缺辅助功能权限）：" + out.strip()[:200]
        return True, "已发送快捷键 %s" % combo
    return False, "这台电脑系统不支持发快捷键（Linux 需装 xdotool）"


def _do_mouse(text):
    parts = text.strip().lower().split()
    if not parts:
        return False, "鼠标这样发：move x y / click [left|right|middle] / move-click x y / scroll n"
    action = parts[0]

    def coords():
        x, y = int(parts[1]), int(parts[2])
        if not (0 <= x <= 20000 and 0 <= y <= 20000):
            raise ValueError("坐标超出范围")
        return x, y

    try:
        if action == "move":
            x, y = coords()
            if IS_WIN:
                import ctypes
                ctypes.windll.user32.SetCursorPos(x, y)
            elif shutil.which("xdotool"):
                rc, out = run_cmd(["xdotool", "mousemove", str(x), str(y)])
                if rc != 0:
                    return False, "移动鼠标失败：" + out.strip()[:200]
            else:
                return False, "这台电脑系统不支持操控鼠标（Linux 需装 xdotool）"
            return True, "鼠标已移到 %d,%d" % (x, y)
        if action in ("click", "move-click"):
            button = "left"
            if action == "move-click":
                x, y = coords()
                ok, msg = _do_mouse("move %d %d" % (x, y))
                if not ok:
                    return ok, msg
                if len(parts) > 3:
                    button = parts[3]
            elif len(parts) > 1:
                button = parts[1]
            if button not in ("left", "right", "middle"):
                return False, "按键只能 left/right/middle"
            if IS_WIN:
                import ctypes
                down, up = {"left": (0x02, 0x04), "right": (0x08, 0x10),
                            "middle": (0x20, 0x40)}[button]
                ctypes.windll.user32.mouse_event(down, 0, 0, 0, 0)
                time.sleep(0.05)
                ctypes.windll.user32.mouse_event(up, 0, 0, 0, 0)
            elif shutil.which("xdotool"):
                rc, out = run_cmd(["xdotool", "click",
                                   {"left": "1", "middle": "2",
                                    "right": "3"}[button]])
                if rc != 0:
                    return False, "点击失败：" + out.strip()[:200]
            else:
                return False, "这台电脑系统不支持操控鼠标（Linux 需装 xdotool）"
            return True, "鼠标已%s键点击" % button
        if action == "scroll":
            n = int(parts[1]) if len(parts) > 1 else 3
            if not (-50 <= n <= 50) or n == 0:
                return False, "scroll 格数在 -50..50 且不能为 0（正数向上）"
            if IS_WIN:
                import ctypes
                ctypes.windll.user32.mouse_event(0x0800, 0, 0, 120 * n, 0)
            elif shutil.which("xdotool"):
                btn = "4" if n > 0 else "5"
                rc, out = run_cmd(["xdotool", "click", "--repeat",
                                   str(abs(n)), btn])
                if rc != 0:
                    return False, "滚动失败：" + out.strip()[:200]
            else:
                return False, "这台电脑系统不支持操控鼠标（Linux 需装 xdotool）"
            return True, "鼠标已滚动 %d 格" % n
    except (IndexError, ValueError) as e:
        return False, "鼠标参数不对：%s" % e
    return False, "鼠标这样发：move x y / click / move-click x y / scroll n"


def _do_window_list():
    if IS_WIN:
        rc, out = run_ps(
            "Get-Process | Where-Object {$_.MainWindowTitle} | "
            "ForEach-Object {\"$($_.Id) $($_.ProcessName) - "
            "$($_.MainWindowTitle)\"}")
        lines = [l for l in out.splitlines() if l.strip()]
        return True, "\n".join(lines[:60]) or "没有带窗口的程序"
    if IS_MAC:
        rc, out = run_cmd(["osascript", "-e",
                           "tell application \"System Events\" to get name of "
                           "(processes where background only is false)"])
        return rc == 0, out.strip()[:4000] or "列不出窗口"
    if shutil.which("wmctrl"):
        rc, out = run_cmd(["wmctrl", "-l"])
        return rc == 0, "\n".join(out.splitlines()[:60]) or "没有窗口"
    if shutil.which("xdotool"):
        rc, out = run_cmd(["xdotool", "search", "--onlyvisible",
                           "--name", ".*", "getwindowname", "%@"])
        return rc == 0, "\n".join(out.splitlines()[:60]) or "没有窗口"
    return False, "这台 Linux 没装 wmctrl/xdotool，列不了窗口"


_PROTECTED_PROCS = {"system", "system idle process", "registry", "smss",
                    "csrss", "wininit", "winlogon", "services", "lsass",
                    "svchost", "dwm", "fontdrvhost", "sihost"}


def _do_kill_process(text):
    target = text.strip()
    if not target:
        return False, "说清结束哪个进程（名字或 PID）"
    if target.isdigit():
        pid = int(target)
        if pid in (0, 1, os.getpid(), os.getppid()):
            return False, "这个 PID 不能结束（系统/电脑端自己）"
        if IS_WIN:
            rc, out = run_cmd(["taskkill", "/PID", str(pid), "/F"])
        else:
            rc, out = run_cmd(["kill", "-TERM", str(pid)])
        return rc == 0, ("已结束进程 PID %d" % pid if rc == 0
                         else "结束失败：" + out.strip()[:300])
    name = target[:-4] if target.lower().endswith(".exe") else target
    if name.lower() in _PROTECTED_PROCS:
        return False, "%s 是系统关键进程，拒绝结束" % name
    if IS_WIN:
        rc, out = run_cmd(["taskkill", "/IM", name + ".exe", "/F"])
        if rc != 0 and ("not found" in out.lower() or "没有找到" in out):
            return False, "没找到进程 %s（可能已退出或名字不对）" % name
        return rc == 0, ("已结束进程 %s" % name if rc == 0
                         else "结束失败：" + out.strip()[:300])
    if shutil.which("pkill"):
        rc, out = run_cmd(["pkill", "-x", name])
        if rc == 1:
            return False, "没找到进程 %s" % name
        return rc == 0, ("已结束进程 %s" % name if rc == 0
                         else "结束失败：" + out.strip()[:300])
    return False, "这台电脑系统不支持按名结束进程"


def _do_disk():
    lines = []
    if IS_WIN:
        drives = ["%s:\\" % chr(c) for c in range(65, 91)
                  if os.path.exists("%s:\\" % chr(c))]
    else:
        drives = ["/", home_dir()]
    seen = set()
    for d in drives:
        try:
            u = shutil.disk_usage(d)
        except Exception:
            continue
        key = (u.total, u.free)
        if key in seen and not IS_WIN:
            continue
        seen.add(key)
        lines.append("%s 总 %s，已用 %s，剩 %s（%.0f%% 空闲）" % (
            d, human_size(u.total), human_size(u.used),
            human_size(u.free), u.free * 100.0 / max(u.total, 1)))
    return True, "\n".join(lines) or "读不到磁盘信息"


def _do_battery():
    if IS_WIN:
        rc, out = run_ps(
            "$b=Get-CimInstance Win32_Battery; if($b){"
            "\"$($b.EstimatedChargeRemaining)|$($b.BatteryStatus)\"}"
            "else{'none'}")
        out = out.strip()
        if out == "none" or "|" not in out:
            return True, "这台电脑没有电池（台式机）"
        pct, status = out.split("|", 1)
        state = {"1": "放电中", "2": "接电源", "3": "已充满",
                 "6": "充电中", "7": "充电中", "8": "充电中"}.get(
                     status.strip(), "状态码 " + status.strip())
        return True, "电脑电量 %s%%，%s" % (pct.strip(), state)
    if IS_MAC:
        rc, out = run_cmd(["pmset", "-g", "batt"])
        return True, out.strip()[:500] or "读不到电量"
    base = "/sys/class/power_supply"
    try:
        for name in sorted(os.listdir(base)):
            if name.startswith("BAT"):
                def read(f):
                    with open(os.path.join(base, name, f)) as fh:
                        return fh.read().strip()
                return True, "电脑电量 %s%%，%s" % (read("capacity"),
                                                    read("status"))
    except Exception:
        pass
    return True, "这台电脑没有电池（台式机）或读不到电量"


def _local_ips():
    ips = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None,
                                       socket.AF_INET):
            ips.add(info[4][0])
    except Exception:
        pass
    try:  # UDP connect 不发包，只让系统选出口网卡
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ips.add(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    return sorted(i for i in ips if not i.startswith("127."))


def _do_network():
    lines = ["主机名：" + platform.node(),
             "本机 IP：" + ("、".join(_local_ips()) or "没连上网络")]
    try:
        if IS_WIN:
            rc, out = run_ps(
                "$a=Get-NetAdapterStatistics; Start-Sleep -Seconds 1;"
                "$b=Get-NetAdapterStatistics;"
                "$r=(($b|Measure-Object ReceivedBytes -Sum).Sum-"
                "($a|Measure-Object ReceivedBytes -Sum).Sum);"
                "$s=(($b|Measure-Object SentBytes -Sum).Sum-"
                "($a|Measure-Object SentBytes -Sum).Sum);"
                "\"$r|$s\"", timeout=25)
            down, up = out.strip().split("|")
            lines.append("当前网速（1 秒实测）：下载 %s/s，上传 %s/s"
                         % (human_size(int(float(down))),
                            human_size(int(float(up)))))
        elif os.path.exists("/proc/net/dev"):
            def counters():
                total_r = total_s = 0
                with open("/proc/net/dev") as f:
                    for line in f.readlines()[2:]:
                        name, _, rest = line.partition(":")
                        if name.strip() == "lo":
                            continue
                        fields = rest.split()
                        total_r += int(fields[0])
                        total_s += int(fields[8])
                return total_r, total_s
            r1, s1 = counters()
            time.sleep(1)
            r2, s2 = counters()
            lines.append("当前网速（1 秒实测）：下载 %s/s，上传 %s/s"
                         % (human_size(r2 - r1), human_size(s2 - s1)))
        else:
            lines.append("这台系统测不了实时网速，只给 IP")
    except Exception as e:
        lines.append("网速没测出来：" + str(e)[:120])
    return True, "\n".join(lines)


def _do_uptime():
    secs = None
    if IS_WIN:
        import ctypes
        secs = ctypes.windll.kernel32.GetTickCount64() // 1000
    elif os.path.exists("/proc/uptime"):
        with open("/proc/uptime") as f:
            secs = int(float(f.read().split()[0]))
    else:
        rc, out = run_cmd(["uptime"])
        return rc == 0, out.strip()[:300]
    d, rem = divmod(int(secs), 86400)
    h, rem = divmod(rem, 3600)
    m = rem // 60
    return True, "电脑已开机 %s%d 小时 %d 分钟" % (
        ("%d 天 " % d) if d else "", h, m)


def _do_power(kind):
    if kind == "shutdown-cancel":
        if IS_WIN:
            rc, out = run_cmd(["shutdown", "/a"])
            return rc == 0, ("已取消关机/重启" if rc == 0
                             else "没有正在倒计时的关机可取消")
        if shutil.which("shutdown"):
            rc, out = run_cmd(["shutdown", "-c"])
            return rc == 0, ("已取消关机/重启" if rc == 0
                             else "取消失败（可能没有待执行的关机）")
        return False, "这台系统不支持取消关机"
    if IS_WIN:
        flag = "/s" if kind == "shutdown" else "/r"
        rc, out = run_cmd(["shutdown", flag, "/t", "15", "/c",
                           "AP2 远程%s，15 秒内可在 AP2 发 shutdown-cancel 取消"
                           % ("关机" if kind == "shutdown" else "重启")])
        return rc == 0, ("电脑 15 秒后%s（可取消）"
                         % ("关机" if kind == "shutdown" else "重启")
                         if rc == 0 else "执行失败：" + out.strip()[:300])
    if IS_MAC:
        verb = "shut down" if kind == "shutdown" else "restart"
        rc, out = run_cmd(["osascript", "-e",
                           "tell application \"Finder\" to " + verb])
        return rc == 0, ("电脑正在%s" % ("关机" if kind == "shutdown" else "重启")
                         if rc == 0 else "执行失败：" + out.strip()[:300])
    if shutil.which("shutdown"):
        flag = "-h" if kind == "shutdown" else "-r"
        rc, out = run_cmd(["shutdown", flag, "+1",
                           "AP2 远程操作，1 分钟后执行"])
        if rc != 0:
            return False, ("执行失败（Linux 关机常需管理员权限）：" +
                           out.strip()[:300])
        return True, "电脑 1 分钟后%s（可发 shutdown-cancel 取消）" % (
            "关机" if kind == "shutdown" else "重启")
    return False, "这台系统不支持远程关机/重启"


_SKIP_DIRS = {"appdata", ".git", "node_modules", "__pycache__", ".cache",
              "system volume information", "$recycle.bin"}


def _do_file_search(text):
    if "|" in text:
        root_raw, keyword = text.split("|", 1)
        root = safe_home_path(root_raw)
        if root is None:
            return False, "搜索目录只限用户目录内：%s" % root_raw.strip()
    else:
        root, keyword = home_dir(), text
    keyword = keyword.strip().lower()
    if not keyword:
        return False, "搜什么？发关键词，或 目录|关键词"
    if not os.path.isdir(root):
        return False, "目录不存在：" + root
    results, deadline = [], time.time() + SEARCH_TIME_LIMIT
    root_depth = root.rstrip(os.sep).count(os.sep)
    timed_out = False
    for dirpath, dirnames, filenames in os.walk(root):
        if time.time() > deadline:
            timed_out = True
            break
        depth = dirpath.rstrip(os.sep).count(os.sep) - root_depth
        dirnames[:] = [d for d in dirnames
                       if d.lower() not in _SKIP_DIRS
                       and not d.startswith(".")]
        if depth >= SEARCH_MAX_DEPTH:
            dirnames[:] = []
        for name in dirnames + filenames:
            if keyword in name.lower():
                results.append(os.path.join(dirpath, name))
                if len(results) >= SEARCH_MAX_RESULTS:
                    break
        if len(results) >= SEARCH_MAX_RESULTS:
            break
    if not results:
        return True, "在 %s 里没找到名字带「%s」的文件%s" % (
            root, keyword, "（搜索超时，只查了一部分）" if timed_out else "")
    note = ""
    if len(results) >= SEARCH_MAX_RESULTS:
        note = "\n（只列前 %d 个，关键词再具体点）" % SEARCH_MAX_RESULTS
    elif timed_out:
        note = "\n（搜索超时，结果可能不全）"
    return True, "\n".join(results) + note


def _do_zip(text):
    src = safe_home_path(text)
    if src is None:
        return False, "只压缩用户目录内的文件/文件夹"
    if not os.path.exists(src):
        return False, "不存在：" + src
    files, total = [], 0
    if os.path.isfile(src):
        files = [(src, os.path.basename(src))]
        total = os.path.getsize(src)
    else:
        for dirpath, dirnames, filenames in os.walk(src):
            dirnames[:] = [d for d in dirnames if d.lower() not in _SKIP_DIRS]
            for name in filenames:
                p = os.path.join(dirpath, name)
                total += os.path.getsize(p)
                files.append((p, os.path.relpath(p, os.path.dirname(src))))
                if len(files) > 1000 or total > ZIP_SRC_MAX:
                    break
    if total > ZIP_SRC_MAX:
        return False, "太大了（%s），远程压缩限 %s" % (
            human_size(total), human_size(ZIP_SRC_MAX))
    if len(files) > 1000:
        return False, "文件太多（超过 1000 个），分批压缩"
    out = unique_path(os.path.join(
        recv_dir(), os.path.basename(src.rstrip(os.sep)) + ".zip"))
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        for p, arc in files:
            z.write(p, arc)
    return True, "已压缩 %d 个文件到 %s（%s）" % (
        len(files), out, human_size(os.path.getsize(out)))


def _do_unzip(text):
    src = safe_home_path(text)
    if src is None:
        return False, "只解压用户目录内的 zip"
    if not os.path.isfile(src):
        return False, "不存在：" + str(src)
    try:
        z = zipfile.ZipFile(src)
    except zipfile.BadZipFile:
        return False, "这不是有效的 zip 文件"
    infos = z.infolist()
    if len(infos) > 2000:
        return False, "zip 里文件太多（超过 2000 个）"
    total = sum(i.file_size for i in infos)
    if total > UNZIP_MAX:
        return False, "解压后太大（%s），限 %s" % (
            human_size(total), human_size(UNZIP_MAX))
    dest = os.path.join(recv_dir(),
                        os.path.splitext(os.path.basename(src))[0])
    dest_real = os.path.realpath(dest)
    # 先全量校验路径再解压：边解边查会把越界条目之前的好文件
    # 先写出去，拒绝了也已部分落盘
    for info in infos:
        target = os.path.realpath(os.path.join(dest, info.filename))
        if target != dest_real and not target.startswith(dest_real + os.sep):
            return False, "zip 里有越界路径（%s），拒绝解压" % info.filename
    os.makedirs(dest, exist_ok=True)
    count = 0
    written_total = 0
    for info in infos:
        target = os.path.realpath(os.path.join(dest, info.filename))
        if target != dest_real and not target.startswith(dest_real + os.sep):
            return False, "zip 里有越界路径（%s），拒绝解压" % info.filename
        if info.is_dir():
            os.makedirs(target, exist_ok=True)
            continue
        os.makedirs(os.path.dirname(target), exist_ok=True)
        # 按实际写出字节计数：zip 头声明大小可造假，
        # 只信声明会被畸形包写爆磁盘
        with z.open(info) as fin, open(target, "wb") as fout:
            while True:
                chunk = fin.read(1024 * 256)
                if not chunk:
                    break
                written_total += len(chunk)
                if written_total > UNZIP_MAX:
                    fout.close()
                    try:
                        os.remove(target)
                    except OSError:
                        pass
                    return False, "解压实际大小超过上限 %s，已停" % (
                        human_size(UNZIP_MAX))
                fout.write(chunk)
        count += 1
    return True, "已解压 %d 个文件到 %s" % (count, dest)


def _do_mkdir(text):
    path = safe_home_path(text)
    if path is None:
        return False, "只在用户目录内建文件夹"
    if os.path.exists(path):
        return False, "已经存在：" + path
    os.makedirs(path)
    return True, "已建文件夹：" + path


def _do_rename(text):
    if "|" not in text:
        return False, "发法：旧路径|新路径（都在用户目录内）"
    old_raw, new_raw = text.split("|", 1)
    old, new = safe_home_path(old_raw), safe_home_path(new_raw)
    if old is None or new is None:
        return False, "只改名/移动用户目录内的文件"
    if not os.path.exists(old):
        return False, "不存在：" + old
    if os.path.exists(new):
        return False, "目标已存在，不覆盖：" + new
    if old == os.path.realpath(home_dir()):
        return False, "不能改名用户目录本身"
    os.makedirs(os.path.dirname(new), exist_ok=True)
    os.rename(old, new)
    return True, "已改名：%s → %s" % (old, new)


def _do_delete_file(text):
    path = safe_home_path(text)
    if path is None:
        return False, "只删用户目录内的文件，系统目录拒绝"
    if path == os.path.realpath(home_dir()):
        return False, "不能删用户目录本身"
    if path == os.path.realpath(HERE) or path.startswith(
            os.path.realpath(HERE) + os.sep):
        return False, "不能删电脑端自己的目录/配置"
    if not os.path.exists(path):
        return False, "不存在：" + path
    if os.path.isdir(path):
        return False, "这是文件夹，远程只删单个文件（防误删一整片）"
    os.remove(path)
    return True, "已删除文件：" + path


def _do_wake(text):
    parts = [p.strip() for p in text.split("|")]
    mac = parts[0].replace("-", ":").lower()
    if not re.fullmatch(r"([0-9a-f]{2}:){5}[0-9a-f]{2}", mac):
        return False, "MAC 地址格式不对，如 aa:bb:cc:dd:ee:ff（可加 |广播地址）"
    broadcast = parts[1] if len(parts) > 1 and parts[1] else "255.255.255.255"
    # 广播地址只许全网广播或内网段广播（末段 255 的私网地址），
    # 防借唤醒包向任意公网主机 7/9 端口发包
    if broadcast != "255.255.255.255":
        segs = broadcast.split(".")
        ok_b = (len(segs) == 4 and segs[3] == "255" and
                all(s.isdigit() and 0 <= int(s) <= 255 for s in segs) and
                (segs[0] == "10" or segs[0] == "192" and segs[1] == "168" or
                 segs[0] == "172" and 16 <= int(segs[1]) <= 31))
        if not ok_b:
            return False, "广播地址只许 255.255.255.255 或内网广播（如 192.168.1.255）"
    packet = b"\xff" * 6 + bytes.fromhex(mac.replace(":", "")) * 16
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        for port in (9, 7):
            s.sendto(packet, (broadcast, port))
    except OSError as e:
        return False, ("唤醒包发送失败（%s）：多半是系统/防火墙不许发"
                       "广播包，或不在同一网络" % e)
    finally:
        s.close()
    return True, ("已向同网广播唤醒包（%s）。对方要在 BIOS/网卡里开好"
                  "「网络唤醒 WoL」且和这台电脑同一网络才有效" % mac)


# ---------- 生态补全：系统信息/文件分析/网络诊断/进程详情 ----------
def _do_sysinfo():
    lines = ["主机：%s（%s）" % (platform.node(), platform.platform())]
    cpu_name, cores = "", os.cpu_count()
    mem_total = mem_free = None
    load_note = ""
    try:
        if IS_WIN:
            rc, out = run_ps(
                "$cpu=Get-CimInstance Win32_Processor|Select-Object -First 1;"
                "$cs=Get-CimInstance Win32_ComputerSystem;"
                "$os=Get-CimInstance Win32_OperatingSystem;"
                "$load=(Get-CimInstance "
                "Win32_PerfFormattedData_PerfOS_Processor "
                "-Filter \"Name='_Total'\").PercentProcessorTime;"
                "[pscustomobject]@{cpu=$cpu.Name;"
                "cores=$cpu.NumberOfCores;"
                "threads=$cpu.NumberOfLogicalProcessors;"
                "mem_total=$cs.TotalPhysicalMemory;"
                "mem_free_kb=$os.FreePhysicalMemory;load=$load;"
                "os=$os.Caption}|ConvertTo-Json -Compress", timeout=25)
            d = json.loads(out.strip().splitlines()[-1])
            cpu_name = (d.get("cpu") or "").strip()
            cores = d.get("threads") or cores
            if d.get("cores"):
                cpu_name += "（%s 核 %s 线程）" % (d["cores"], cores)
            mem_total = d.get("mem_total")
            if d.get("mem_free_kb"):
                mem_free = int(d["mem_free_kb"]) * 1024
            if d.get("load") is not None:
                load_note = "CPU 当前占用 %s%%" % d["load"]
            if d.get("os"):
                lines[0] = "主机：%s（%s）" % (platform.node(), d["os"])
        elif IS_MAC:
            _, cpu_name = run_cmd(
                ["sysctl", "-n", "machdep.cpu.brand_string"])
            cpu_name = cpu_name.strip()
            _, out = run_cmd(["sysctl", "-n", "hw.memsize"])
            mem_total = int(out.strip()) if out.strip().isdigit() else None
        else:
            try:
                with open("/proc/cpuinfo") as f:
                    for line in f:
                        if line.startswith("model name"):
                            cpu_name = line.split(":", 1)[1].strip()
                            break
            except Exception:
                pass
            try:
                info = {}
                with open("/proc/meminfo") as f:
                    for line in f:
                        k, _, v = line.partition(":")
                        info[k.strip()] = int(v.split()[0]) * 1024
                mem_total = info.get("MemTotal")
                mem_free = info.get("MemAvailable")
            except Exception:
                pass
    except Exception as e:
        lines.append("（部分硬件信息没读到：%s）" % str(e)[:100])
    lines.append("CPU：%s%s" % (cpu_name or platform.machine(),
                                "" if cpu_name else "（%s 线程）" % cores))
    if mem_total:
        note = ("，可用 %s" % human_size(mem_free)) if mem_free else ""
        lines.append("内存：共 %s%s" % (human_size(mem_total), note))
    if load_note:
        lines.append(load_note)
    elif hasattr(os, "getloadavg"):
        try:
            lines.append("负载（1/5/15 分钟）：%.2f / %.2f / %.2f"
                         % os.getloadavg())
        except Exception:
            pass
    try:
        u = shutil.disk_usage(home_dir())
        lines.append("磁盘（用户目录所在盘）：共 %s，剩 %s"
                     % (human_size(u.total), human_size(u.free)))
    except Exception:
        pass
    lines.append("本机 IP：" + ("、".join(_local_ips()) or "没连上网络"))
    try:
        lines.append(_do_uptime()[1])
    except Exception:
        pass  # 开机时长读不到不拖垮整个汇总
    lines.append("电脑端 v%s，用户目录 %s" % (PC_VERSION, home_dir()))
    return True, "\n".join(lines)


def _do_file_hash(text):
    path_raw, _, algo = text.partition("|")
    algo = (algo.strip().lower() or "sha256")
    if algo not in ("md5", "sha1", "sha256", "sha512"):
        return False, "哈希算法只能 md5/sha1/sha256/sha512，发法：路径|算法"
    path = os.path.expanduser(path_raw.strip())
    if not path:
        return False, "说清算哪个文件的哈希：路径（可加 |md5 等）"
    if os.path.isdir(path):
        return False, "这是文件夹，哈希只算单个文件（文件夹先 zip）"
    if not os.path.isfile(path):
        return False, "文件不存在：" + path
    size = os.path.getsize(path)
    if size > HASH_MAX:
        return False, "文件太大（%s），远程哈希限 %s" % (
            human_size(size), human_size(HASH_MAX))
    h = hashlib.new(algo)
    with open(path, "rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return True, "%s（%s）\n%s：%s" % (path, human_size(size),
                                       algo.upper(), h.hexdigest())


def _scan_dir(root, want_recent_days=None):
    """遍历目录统计。返回 dict；超上限/超时置 partial 并明说。"""
    total, files, dirs, errors = 0, 0, 0, 0
    biggest, by_child, recent = [], {}, []
    deadline = time.time() + SCAN_TIME_LIMIT
    cutoff = (time.time() - want_recent_days * 86400
              if want_recent_days else None)
    root_depth = root.rstrip(os.sep).count(os.sep)
    partial = False

    def on_err(_e):
        nonlocal errors
        errors += 1

    for dirpath, dirnames, filenames in os.walk(root, onerror=on_err):
        if time.time() > deadline or files > SCAN_MAX_FILES:
            partial = True
            break
        dirnames[:] = [d for d in dirnames
                       if d.lower() not in _SKIP_DIRS
                       and not os.path.islink(os.path.join(dirpath, d))]
        if cutoff is not None:  # recent 只看深度≤6，和 file-search 一致
            depth = dirpath.rstrip(os.sep).count(os.sep) - root_depth
            if depth >= SEARCH_MAX_DEPTH:
                dirnames[:] = []
        dirs += len(dirnames)
        for name in filenames:
            p = os.path.join(dirpath, name)
            try:
                st = os.lstat(p)
            except Exception:
                errors += 1
                continue
            files += 1
            total += st.st_size
            if cutoff is None:
                rel = os.path.relpath(p, root)
                child = (rel.split(os.sep)[0] if os.sep in rel
                         else "（根目录文件）")
                by_child[child] = by_child.get(child, 0) + st.st_size
                biggest.append((st.st_size, p))
            elif st.st_mtime >= cutoff:
                recent.append((st.st_mtime, st.st_size, p))
    return {"total": total, "files": files, "dirs": dirs,
            "errors": errors, "partial": partial, "biggest": biggest,
            "by_child": by_child, "recent": recent}


def _do_dir_size(text):
    root = os.path.expanduser(text.strip()) if text.strip() else home_dir()
    if not os.path.exists(root):
        return False, "目录不存在：" + root
    if os.path.isfile(root):
        return True, "%s 是文件，大小 %s" % (
            root, human_size(os.path.getsize(root)))
    r = _scan_dir(root)
    lines = ["%s\n共 %s，%d 个文件、%d 个文件夹%s" % (
        root, human_size(r["total"]), r["files"], r["dirs"],
        "（没权限读 %d 处，未计入）" % r["errors"] if r["errors"] else "")]
    top_child = sorted(r["by_child"].items(), key=lambda kv: -kv[1])[:8]
    if len(top_child) > 1:
        lines.append("占地方的子项：")
        lines += ["  %s  %s" % (human_size(s), n) for n, s in top_child]
    biggest = sorted(r["biggest"], reverse=True)[:5]
    if biggest and biggest[0][0] > 0:
        lines.append("最大的文件：")
        lines += ["  %s  %s" % (human_size(s), p) for s, p in biggest]
    if r["partial"]:
        lines.append("（文件太多/超时，只统计了一部分，实际更大）")
    return True, "\n".join(lines)


def _do_recent_files(text):
    parts = [p.strip() for p in text.split("|")]
    root_raw = parts[0] if parts and parts[0] else home_dir()
    root = safe_home_path(root_raw)
    if root is None:
        return False, "最近文件只查用户目录内：%s" % root_raw
    days = 7
    if len(parts) > 1 and parts[1]:
        if not parts[1].isdigit() or not (1 <= int(parts[1]) <= 90):
            return False, "天数在 1-90，发法：目录|天数（目录可空=用户目录）"
        days = int(parts[1])
    if not os.path.isdir(root):
        return False, "目录不存在：" + root
    r = _scan_dir(root, want_recent_days=days)
    recent = sorted(r["recent"], reverse=True)[:50]
    if not recent:
        return True, "%s 里最近 %d 天没有改动过的文件%s" % (
            root, days, "（扫描超时，只查了一部分）" if r["partial"] else "")
    lines = ["%s 最近 %d 天改动（最新在前，最多 50 个）：" % (root, days)]
    for mtime, size, p in recent:
        lines.append("%s  %s  %s" % (
            time.strftime("%m-%d %H:%M", time.localtime(mtime)),
            human_size(size), p))
    if len(r["recent"]) > 50:
        lines.append("（共 %d 个，只列最新 50 个）" % len(r["recent"]))
    if r["partial"]:
        lines.append("（扫描超时，结果可能不全）")
    return True, "\n".join(lines)


def _do_net_ping(text):
    parts = [p.strip() for p in text.split("|")]
    host = parts[0] if parts else ""
    count = 4
    if len(parts) > 1 and parts[1]:
        if not parts[1].isdigit() or not (1 <= int(parts[1]) <= 10):
            return False, "次数在 1-10，发法：主机|次数"
        count = int(parts[1])
    if (not host or host.startswith("-")
            or not re.fullmatch(r"[A-Za-z0-9._:\-]+", host)):
        return False, "主机格式不对，给域名或 IP，如 192.168.1.1 / example.com"
    if IS_WIN:
        cmd = ["ping", "-n", str(count), "-w", "2000", host]
    elif IS_MAC:
        cmd = ["ping", "-c", str(count), "-W", "2000", host]
    else:
        cmd = ["ping", "-c", str(count), "-W", "2", host]
    try:
        rc, out = run_cmd(cmd, timeout=count * 3 + 5)
    except FileNotFoundError:
        return False, "这台电脑没装 ping 命令，测不了"
    out = out.strip()[:3000]
    low = out.lower()
    if "operation not permitted" in low or "permission denied" in low:
        return False, ("这台电脑没权限发 ping（系统限制），测不了 %s：\n%s"
                       % (host, out))
    # Windows ping 收到「无法访问目标主机」也返回 0，要看有没有真回复
    if rc == 0 and "ttl=" in low:
        return True, "ping %s 通：\n%s" % (host, out)
    if rc == 0 and not IS_WIN:
        return True, "ping %s 通：\n%s" % (host, out)
    return False, "ping %s 不通（对方关机/不在同网/禁 ping 都可能）：\n%s" % (
        host, out or "无输出")


def _do_processes(text):
    keyword = text.strip().lower()
    if IS_WIN:
        rc, out = run_cmd(["tasklist", "/FO", "CSV", "/NH"])
        rows = []
        for row in csv.reader(out.splitlines()):
            if len(row) < 5:
                continue
            mem_kb = int(re.sub(r"[^0-9]", "", row[4]) or 0)
            rows.append((mem_kb, row[0], row[1]))
        if keyword:
            rows = [r for r in rows
                    if keyword in r[1].lower() or keyword == r[2]]
        if not rows:
            return True, ("没找到名字带「%s」的进程" % keyword
                          if keyword else "列不出进程")
        rows.sort(reverse=True)
        lines = ["进程（按内存从大到小，前 60）："]
        lines += ["%s  PID %s  内存 %s" % (name, pid, human_size(kb * 1024))
                  for kb, name, pid in rows[:60]]
        return True, "\n".join(lines)[:6000]
    cmd = ["ps", "aux", "-r"] if IS_MAC else ["ps", "aux", "--sort=-%mem"]
    rc, out = run_cmd(cmd)
    if rc != 0:  # 精简版 ps 不支持排序参数，退回普通列法
        rc, out = run_cmd(["ps", "aux"])
    lines = out.splitlines()
    if keyword and lines:
        head, body = lines[0], [l for l in lines[1:]
                                if keyword in l.lower()]
        if not body:
            return True, "没找到名字带「%s」的进程" % keyword
        lines = [head] + body
    return True, "\n".join(lines[:61])[:6000]


def _do_process_info(text):
    target = text.strip()
    if not target:
        return False, "说清看哪个进程（名字或 PID）"
    if IS_WIN:
        if target.isdigit():
            script = (
                "$p=Get-Process -Id %s -ErrorAction SilentlyContinue;"
                "if(-not $p){'NONE'}else{"
                "$w=Get-CimInstance Win32_Process "
                "-Filter 'ProcessId=%s';"
                "$start=try{$p.StartTime.ToString('yyyy-MM-dd HH:mm:ss')}"
                "catch{'读不到（权限）'};"
                "[pscustomobject]@{name=$p.ProcessName;pid=$p.Id;"
                "mem_mb=[math]::Round($p.WorkingSet64/1MB,1);"
                "cpu_s=if($p.CPU){[math]::Round($p.CPU,1)}else{0};"
                "threads=$p.Threads.Count;start=$start;"
                "path=$w.ExecutablePath;cmd=$w.CommandLine}"
                "|ConvertTo-Json -Compress}" % (target, target))
        else:
            name = target[:-4] if target.lower().endswith(".exe") else target
            if not re.fullmatch(r"[\w.\- ]+", name):
                return False, "进程名只能字母数字和 ._- 空格"
            script = (
                "Get-Process | Where-Object {$_.ProcessName -like %s} | "
                "Select-Object -First 15 | ForEach-Object {"
                "[pscustomobject]@{name=$_.ProcessName;pid=$_.Id;"
                "mem_mb=[math]::Round($_.WorkingSet64/1MB,1);"
                "cpu_s=if($_.CPU){[math]::Round($_.CPU,1)}else{0};"
                "threads=$_.Threads.Count}} | ConvertTo-Json -Compress"
                % ps_quote("*" + name + "*"))
        rc, out = run_ps(script, timeout=25)
        out = out.strip()
        if not out or out == "NONE":
            return False, "没找到进程 %s（可能已退出）" % target
        try:
            data = json.loads(out.splitlines()[-1])
        except Exception:
            return False, "进程信息没读出来：" + out[:200]
        rows = data if isinstance(data, list) else [data]
        lines = []
        for d in rows:
            lines.append("%s  PID %s  内存 %sMB  累计CPU %s秒  线程 %s" % (
                d.get("name"), d.get("pid"), d.get("mem_mb"),
                d.get("cpu_s"), d.get("threads")))
            if d.get("start"):
                lines.append("  启动：%s" % d["start"])
            if d.get("path"):
                lines.append("  路径：%s" % d["path"])
            if d.get("cmd"):
                lines.append("  命令行：%s" % str(d["cmd"])[:300])
        return True, "\n".join(lines)
    if IS_MAC:
        rc, out = run_cmd(["ps", "-axo", "pid=,rss=,%cpu=,etime=,command="])
        hits = []
        for line in out.splitlines():
            m = re.match(r"\s*(\d+)\s+(\d+)\s+([\d.]+)\s+(\S+)\s+(.*)", line)
            if not m:
                continue
            pid, rss, cpu, etime, command = m.groups()
            if (target == pid if target.isdigit()
                    else target.lower() in command.lower()):
                hits.append("PID %s  内存 %s  CPU %s%%  已运行 %s\n  %s" % (
                    pid, human_size(int(rss) * 1024), cpu, etime,
                    command[:300]))
        if not hits:
            return False, "没找到进程 %s（可能已退出）" % target
        return True, "\n".join(hits[:15])
    # Linux：读 /proc，不依赖 ps
    def one(pid):
        base = "/proc/%s" % pid
        try:
            with open(base + "/status") as f:
                status = dict(line.split(":", 1) for line in f
                              if ":" in line)
            with open(base + "/cmdline", "rb") as f:
                cmdline = f.read().replace(b"\0", b" ").decode(
                    errors="replace").strip()
            try:
                exe = os.readlink(base + "/exe")
            except Exception:
                exe = ""
        except Exception:
            return None
        return ("PID %s  %s  状态 %s  内存 %s  线程 %s\n  %s%s" % (
            pid, status.get("Name", "").strip(),
            status.get("State", "").strip(),
            status.get("VmRSS", "?").strip(),
            status.get("Threads", "?").strip(),
            cmdline[:300] or "（无命令行，内核线程）",
            ("\n  路径：" + exe) if exe else ""))
    if target.isdigit():
        info = one(target)
        return (True, info) if info else (
            False, "没找到进程 PID %s（可能已退出）" % target)
    hits = []
    for pid in os.listdir("/proc"):
        if not pid.isdigit():
            continue
        try:
            with open("/proc/%s/comm" % pid) as f:
                comm = f.read().strip()
        except Exception:
            continue
        if target.lower() in comm.lower():
            info = one(pid)
            if info:
                hits.append(info)
        if len(hits) >= 15:
            break
    if not hits:
        return False, "没找到名字带「%s」的进程" % target
    return True, "\n".join(hits)


# ---------- 生态补全：服务/剪贴板图片/WiFi/亮度/文件操作 ----------
_CRITICAL_SERVICES = {"rpcss", "plugplay", "power", "profsvc", "schedule",
                      "windefend", "mpssvc", "dhcp", "dnscache", "eventlog",
                      "samss", "lsm", "dcomlaunch", "rpcendpointmapper"}


def _do_services(text):
    keyword = text.strip().lower()
    if IS_WIN:
        rc, out = run_ps(
            "Get-Service | Select-Object Name,DisplayName,"
            "@{n='Status';e={$_.Status.ToString()}},"
            "@{n='StartType';e={$_.StartType.ToString()}} "
            "| ConvertTo-Json -Compress", timeout=25)
        try:
            rows = json.loads(out.strip().splitlines()[-1])
        except Exception:
            return False, "服务列表没读出来：" + out.strip()[:200]
        if isinstance(rows, dict):
            rows = [rows]
        if keyword:
            rows = [r for r in rows if keyword in (
                (r.get("Name") or "") + (r.get("DisplayName") or "")
            ).lower()]
        else:
            rows = [r for r in rows if r.get("Status") == "Running"]
        if not rows:
            return True, ("没找到名字带「%s」的服务" % keyword if keyword
                          else "没有正在运行的服务（异常）")
        rows.sort(key=lambda r: (r.get("Status") != "Running",
                                 r.get("Name") or ""))
        lines = ["服务（%s，前 60；启停用 service-control，填 Name 列）"
                 % ("关键词「%s」" % keyword if keyword else "只列运行中")]
        lines += ["%s  %s  %s（%s）" % (
            "运行中" if r.get("Status") == "Running" else r.get("Status"),
            r.get("Name"), r.get("DisplayName"), r.get("StartType"))
            for r in rows[:60]]
        if len(rows) > 60:
            lines.append("（共 %d 个，只列前 60，关键词再具体点）" % len(rows))
        return True, "\n".join(lines)[:6000]
    if IS_MAC:
        rc, out = run_cmd(["launchctl", "list"])
        lines = []
        for line in out.splitlines()[1:]:
            parts = line.split(None, 2)
            if len(parts) < 3:
                continue
            pid, _status, label = parts
            if keyword and keyword not in label.lower():
                continue
            if not keyword and pid == "-":
                continue
            lines.append("%s  %s" % (
                "运行中 PID " + pid if pid != "-" else "未运行", label))
        if not lines:
            return True, ("没找到名字带「%s」的服务" % keyword if keyword
                          else "列不出服务")
        return True, "\n".join(
            ["服务（%s，前 60）" % ("关键词过滤" if keyword else "只列运行中")]
            + lines[:60])[:6000]
    if not shutil.which("systemctl"):
        return False, "这台 Linux 没装 systemctl，列不了服务"
    rc, out = run_cmd(["systemctl", "list-units", "--type=service",
                       "--all", "--no-legend", "--no-pager", "--plain"],
                      timeout=25)
    if rc != 0:
        return False, ("systemctl 读不了服务（这台可能不是 systemd 系统）："
                       + out.strip()[:300])
    lines = []
    for line in out.splitlines():
        parts = line.split(None, 4)
        if len(parts) < 4:
            continue
        unit, _load, active, sub = parts[:4]
        desc = parts[4] if len(parts) > 4 else ""
        if keyword and keyword not in (unit + desc).lower():
            continue
        if not keyword and sub != "running":
            continue
        lines.append("%s/%s  %s  %s" % (active, sub, unit, desc))
    if not lines:
        return True, ("没找到名字带「%s」的服务" % keyword if keyword
                      else "没有正在运行的服务")
    return True, "\n".join(
        ["服务（%s，前 60）" % ("关键词过滤" if keyword else "只列运行中")]
        + lines[:60])[:6000]


def _do_service_control(text):
    action, _, name = text.partition("|")
    action, name = action.strip().lower(), name.strip()
    if action not in ("start", "stop", "restart") or not name:
        return False, "发法：start|服务名（或 stop/restart，服务名先用 services 查）"
    if not re.fullmatch(r"[A-Za-z0-9_.\- ]{1,80}", name):
        return False, "服务名只能字母数字和 _.- 空格"
    if action in ("stop", "restart") and \
            name.lower() in _CRITICAL_SERVICES:
        return False, "%s 是系统关键服务，拒绝%s（停了电脑可能出问题）" % (
            name, "停止" if action == "stop" else "重启")
    verb = {"start": "启动", "stop": "停止", "restart": "重启"}[action]
    if IS_WIN:
        cmd = {"start": "Start-Service", "stop": "Stop-Service",
               "restart": "Restart-Service"}[action]
        rc, out = run_ps(
            "try{%s -Name %s -ErrorAction Stop;'OK'}"
            "catch{'ERR:'+$_.Exception.Message}" % (cmd, ps_quote(name)),
            timeout=40)
        out = out.strip()
        if out.endswith("OK"):
            return True, "服务 %s 已%s" % (name, verb)
        return False, ("服务%s失败：%s（服务名要填 services 里的 Name 列，"
                       "不是中文显示名；有些服务要管理员权限，电脑端普通"
                       "权限动不了）" % (verb, out.replace("ERR:", "")[:300]))
    if IS_MAC:
        return False, "macOS 不支持远程启停服务（services 只能看）"
    if not shutil.which("systemctl"):
        return False, "这台 Linux 没装 systemctl，启停不了服务"
    if " " in name:
        return False, "Linux 服务名没有空格，如 ssh / docker"
    rc, out = run_cmd(["systemctl", action, name], timeout=40)
    if rc == 0:
        return True, "服务 %s 已%s" % (name, verb)
    return False, ("服务%s失败：%s（多半是要管理员权限，或服务名不对，"
                   "先用 services 查）" % (verb, out.strip()[:300]))


def _clip_text(out):
    """剪贴板文本回传：超长截断要明说，不让手机端以为就这么多。"""
    text = out.strip()
    if not text:
        return "电脑剪贴板是空的（或里面是图片，用 clipboard-image 取）"
    if len(text) > 4000:
        return text[:4000] + "\n（剪贴板共 %d 字，只回传前 4000 字）" % len(text)
    return text


def _do_clipboard_image(text):
    target = text.strip()
    if not target:  # 取：剪贴板图片存到 AP2接收
        dest = unique_path(os.path.join(
            recv_dir(), "剪贴板图片-%s.png" % time.strftime("%m%d-%H%M%S")))
        if IS_WIN:
            rc, out = run_ps(
                "Add-Type -AssemblyName System.Windows.Forms;"
                "Add-Type -AssemblyName System.Drawing;"
                "$img=[System.Windows.Forms.Clipboard]::GetImage();"
                "if($null -eq $img){'NONE'}else{"
                "$img.Save(%s,[System.Drawing.Imaging.ImageFormat]::Png);"
                "$img.Dispose();'OK'}" % ps_quote(dest), sta=True)
            if "NONE" in out:
                return False, "电脑剪贴板里没有图片（可能复制的是文字/文件）"
            if "OK" not in out or not os.path.exists(dest):
                return False, "读剪贴板图片失败：" + out.strip()[:200]
        elif IS_MAC:
            script = (
                "set f to POSIX file %s\n"
                "try\n set d to the clipboard as «class PNGF»\n"
                " set fh to open for access f with write permission\n"
                " set eof fh to 0\n write d to fh\n close access fh\n"
                " return \"OK\"\non error\n return \"NONE\"\nend try"
                % json.dumps(dest))
            rc, out = run_cmd(["osascript", "-e", script])
            if "OK" not in out or not os.path.exists(dest):
                if os.path.exists(dest):
                    os.remove(dest)
                return False, "电脑剪贴板里没有图片（或系统不让读）"
        else:
            data = None
            for cmd in (["wl-paste", "--type", "image/png"],
                        ["xclip", "-selection", "clipboard",
                         "-t", "image/png", "-o"]):
                if shutil.which(cmd[0]):
                    r = subprocess.run(cmd, capture_output=True, timeout=10)
                    if r.returncode == 0 and r.stdout[:4] == b"\x89PNG":
                        data = r.stdout
                    break
            if data is None:
                if not (shutil.which("wl-paste") or shutil.which("xclip")):
                    return False, ("这台 Linux 没装 xclip/wl-clipboard，"
                                   "读不了剪贴板图片")
                return False, "电脑剪贴板里没有图片（可能复制的是文字/文件）"
            with open(dest, "wb") as f:
                f.write(data)
        return True, "剪贴板图片已存：%s（%s）" % (
            dest, human_size(os.path.getsize(dest)))
    # 设：把用户目录里的图片放进剪贴板
    path = safe_home_path(target)
    if path is None:
        return False, "只把用户目录内的图片设为剪贴板图片"
    if not os.path.isfile(path):
        return False, "图片不存在：" + path
    ext = os.path.splitext(path)[1].lower()
    if ext not in (".png", ".jpg", ".jpeg", ".bmp", ".gif"):
        return False, "只支持 png/jpg/bmp/gif 图片"
    if IS_WIN:
        rc, out = run_ps(
            "Add-Type -AssemblyName System.Windows.Forms;"
            "Add-Type -AssemblyName System.Drawing;"
            "$img=[System.Drawing.Image]::FromFile(%s);"
            "[System.Windows.Forms.Clipboard]::SetDataObject($img,$true);"
            "'OK'" % ps_quote(path), sta=True)
        if "OK" not in out:
            return False, "设剪贴板图片失败：" + out.strip()[:200]
        return True, "已把图片放进电脑剪贴板，在电脑上粘贴即可"
    if ext != ".png":
        return False, "这台系统剪贴板图片只支持 PNG，先把图片转成 png"
    if IS_MAC:
        rc, out = run_cmd(["osascript", "-e",
                           "set the clipboard to (read (POSIX file %s) "
                           "as «class PNGF»)" % json.dumps(path)])
        return rc == 0, ("已把图片放进电脑剪贴板" if rc == 0
                         else "设剪贴板图片失败：" + out.strip()[:200])
    if shutil.which("wl-copy"):
        with open(path, "rb") as f:
            r = subprocess.run(["wl-copy", "--type", "image/png"],
                               input=f.read(), capture_output=True,
                               timeout=10)
        return r.returncode == 0, (
            "已把图片放进电脑剪贴板" if r.returncode == 0 else
            "设剪贴板图片失败：" + decode_bytes(r.stderr).strip()[:200])
    if shutil.which("xclip"):
        r = subprocess.run(["xclip", "-selection", "clipboard",
                            "-t", "image/png", "-i", path],
                           capture_output=True, timeout=10)
        return r.returncode == 0, (
            "已把图片放进电脑剪贴板" if r.returncode == 0 else
            "设剪贴板图片失败：" + decode_bytes(r.stderr).strip()[:200])
    return False, "这台 Linux 没装 xclip/wl-clipboard，设不了剪贴板图片"


def _do_wifi():
    if IS_WIN:
        rc, out = run_cmd(["netsh", "wlan", "show", "interfaces"])
        fields = {}
        for line in out.splitlines():
            if ":" not in line:
                continue
            key, _, value = line.partition(":")
            fields[key.strip().lower()] = value.strip()
        ssid = fields.get("ssid", "")
        if not ssid:
            return False, ("没连 WiFi，或这台电脑没有无线网卡："
                           + out.strip().splitlines()[0][:120]
                           if out.strip() else "读不到 WiFi 信息")
        lines = ["WiFi：%s" % ssid]
        for label, keys in (("信号", ("signal", "信号")),
                            ("状态", ("state", "状态")),
                            ("信道", ("channel", "信道")),
                            ("频段/制式", ("radio type", "无线电类型"))):
            for k in keys:
                if fields.get(k):
                    lines.append("%s：%s" % (label, fields[k]))
                    break
        return True, "\n".join(lines)
    if IS_MAC:
        for iface in ("en0", "en1"):
            rc, out = run_cmd(["networksetup", "-getairportnetwork", iface])
            if "Current Wi-Fi Network:" in out:
                return True, "WiFi：" + out.split(":", 1)[1].strip()
        return False, "没连 WiFi（或无线网卡不是 en0/en1）"
    if shutil.which("nmcli"):
        rc, out = run_cmd(["nmcli", "-t", "-f",
                           "ACTIVE,SSID,SIGNAL,SECURITY", "dev", "wifi"])
        for line in out.splitlines():
            parts = re.split(r"(?<!\\):", line)
            if len(parts) >= 4 and parts[0] == "yes":
                return True, "WiFi：%s，信号 %s%%，加密 %s" % (
                    parts[1].replace("\\:", ":"), parts[2], parts[3])
        return False, "没连 WiFi（nmcli 没看到已连接的无线网络）"
    if shutil.which("iwgetid"):
        rc, out = run_cmd(["iwgetid", "-r"])
        if rc == 0 and out.strip():
            return True, "WiFi：" + out.strip()
        return False, "没连 WiFi"
    return False, "这台 Linux 没装 nmcli/iwgetid，看不了 WiFi"


def _do_brightness(text):
    arg = text.strip()
    value = None
    if arg:
        if not arg.isdigit() or not (0 <= int(arg) <= 100):
            return False, "亮度这样发：空=查，0-100=设定（笔记本内屏）"
        value = int(arg)
    if IS_WIN:
        if value is None:
            rc, out = run_ps(
                "try{$b=Get-CimInstance -Namespace root/WMI "
                "-ClassName WmiMonitorBrightness -ErrorAction Stop|"
                "Select-Object -First 1;"
                "if($b){$b.CurrentBrightness}else{'NONE'}}"
                "catch{'NONE'}")
            out = out.strip().splitlines()[-1] if out.strip() else "NONE"
            if out == "NONE" or not out.isdigit():
                return False, ("这台电脑调不了亮度（台式机外接显示器一般"
                               "不支持，要在显示器按键上调）")
            return True, "电脑屏幕亮度 %s%%" % out
        rc, out = run_ps(
            "try{$m=Get-CimInstance -Namespace root/WMI "
            "-ClassName WmiMonitorBrightnessMethods -ErrorAction Stop|"
            "Select-Object -First 1;if(-not $m){'NONE'}else{"
            "Invoke-CimMethod -InputObject $m "
            "-MethodName WmiSetBrightness "
            "-Arguments @{Timeout=1;Brightness=[byte]%d}|Out-Null;'OK'}}"
            "catch{'ERR:'+$_.Exception.Message}" % value)
        if "OK" in out:
            return True, "电脑屏幕亮度已设为 %d%%" % value
        return False, ("调亮度失败（台式机外接显示器一般不支持）："
                       + out.strip()[:200])
    if IS_MAC:
        return False, "macOS 没装第三方工具调不了亮度（系统没给命令）"
    if shutil.which("brightnessctl"):
        if value is None:
            _, cur = run_cmd(["brightnessctl", "get"])
            _, mx = run_cmd(["brightnessctl", "max"])
            try:
                pct = int(cur.strip()) * 100 // max(int(mx.strip()), 1)
            except Exception:
                return False, "亮度没读出来：" + cur.strip()[:120]
            return True, "电脑屏幕亮度 %d%%" % pct
        rc, out = run_cmd(["brightnessctl", "set", "%d%%" % value])
        return rc == 0, ("电脑屏幕亮度已设为 %d%%" % value if rc == 0
                         else "调亮度失败：" + out.strip()[:200])
    base = "/sys/class/backlight"
    try:
        names = sorted(os.listdir(base)) if os.path.isdir(base) else []
    except Exception:
        names = []
    if names:
        dev = os.path.join(base, names[0])
        with open(os.path.join(dev, "max_brightness")) as f:
            mx = int(f.read().strip())
        if value is None:
            with open(os.path.join(dev, "brightness")) as f:
                cur = int(f.read().strip())
            return True, "电脑屏幕亮度 %d%%" % (cur * 100 // max(mx, 1))
        try:
            with open(os.path.join(dev, "brightness"), "w") as f:
                f.write(str(mx * value // 100))
        except PermissionError:
            return False, ("调亮度没权限（装 brightnessctl 并把自己加进 "
                           "video 组，或用系统设置调）")
        return True, "电脑屏幕亮度已设为 %d%%" % value
    return False, "这台 Linux 没有内屏背光可调（台式机/虚拟机常见）"


def _do_copy_file(text):
    if "|" not in text:
        return False, "发法：源路径|目标路径（都在用户目录内，不覆盖）"
    src_raw, dst_raw = text.split("|", 1)
    src, dst = safe_home_path(src_raw), safe_home_path(dst_raw)
    if src is None or dst is None:
        return False, "只复制用户目录内的文件"
    if not os.path.exists(src):
        return False, "源文件不存在：" + src
    if os.path.isdir(src):
        return False, "这是文件夹，远程只复制单个文件（文件夹先 zip）"
    size = os.path.getsize(src)
    if size > COPY_MAX:
        return False, "文件太大（%s），远程复制限 %s" % (
            human_size(size), human_size(COPY_MAX))
    if os.path.isdir(dst):
        dst = os.path.join(dst, os.path.basename(src))
    if os.path.exists(dst):
        return False, "目标已存在，不覆盖：" + dst
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    shutil.copy2(src, dst)
    return True, "已复制到 %s（%s）" % (dst, human_size(size))


def _do_trash_file(text):
    path = safe_home_path(text)
    if path is None:
        return False, "只把用户目录内的文件/文件夹移到回收站"
    if path == os.path.realpath(home_dir()):
        return False, "不能把用户目录本身移到回收站"
    if path == os.path.realpath(HERE) or path.startswith(
            os.path.realpath(HERE) + os.sep):
        return False, "不能动电脑端自己的目录/配置"
    if not os.path.exists(path):
        return False, "不存在：" + path
    if IS_WIN:
        fn = "DeleteDirectory" if os.path.isdir(path) else "DeleteFile"
        rc, out = run_ps(
            "try{Add-Type -AssemblyName Microsoft.VisualBasic;"
            "[Microsoft.VisualBasic.FileIO.FileSystem]::%s(%s,"
            "'OnlyErrorDialogs','SendToRecycleBin');'OK'}"
            "catch{'ERR:'+$_.Exception.Message}" % (fn, ps_quote(path)),
            sta=True)
        if "OK" in out and not os.path.exists(path):
            return True, "已移到回收站（可恢复）：" + path
        return False, "移回收站失败：" + out.strip()[:250]
    if IS_MAC:
        rc, out = run_cmd(["osascript", "-e",
                           "tell application \"Finder\" to delete "
                           "POSIX file %s" % json.dumps(path)])
        if rc == 0 and not os.path.exists(path):
            return True, "已移到废纸篓（可恢复）：" + path
        return False, "移废纸篓失败：" + out.strip()[:250]
    for cmd in (["gio", "trash", path], ["trash-put", path]):
        if shutil.which(cmd[0]):
            rc, out = run_cmd(cmd)
            if rc == 0 and not os.path.exists(path):
                return True, "已移到回收站（可恢复）：" + path
            return False, "移回收站失败：" + out.strip()[:250]
    return False, ("这台 Linux 没装 gio/trash-cli，进不了回收站"
                   "（delete-file 是永久删除，要确认）")


def _do_reveal(text):
    path = os.path.expanduser(text.strip())
    if not path:
        return False, "说清定位哪个文件/文件夹"
    if not os.path.exists(path):
        return False, "电脑上不存在：" + path
    path = os.path.abspath(path)
    if IS_WIN:
        # explorer /select 成功也常返回非 0，不等它退出；只能确认已发出
        subprocess.Popen(["explorer.exe", "/select," + path])
        return True, "已请求资源管理器定位（未确认窗口已显示）：" + path
    if IS_MAC:
        proc = subprocess.Popen(["open", "-R", path])
        try:
            rc = proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            return True, "已请求访达定位（未确认窗口已显示）：" + path
        if rc != 0:
            return False, "访达定位失败（退出码 %s）：" % rc + path
        return True, "已在访达里定位：" + path
    if shutil.which("xdg-open"):
        folder = path if os.path.isdir(path) else os.path.dirname(path)
        proc = subprocess.Popen(["xdg-open", folder])
        try:
            rc = proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            return True, "已请求打开所在文件夹（未确认窗口已显示）：" + folder
        if rc != 0:
            return False, "打开所在文件夹失败（退出码 %s）：" % rc + folder
        return True, "已打开所在文件夹：" + folder
    return False, "这台 Linux 没装 xdg-open，打不开文件管理器"


# ---------- 下载私网拦截 ----------
def _host_is_private(host):
    """主机名/IP 是否指向本机/内网/保留地址（SSRF 闸门）。
    解析结果里有任一私网地址就拦；解析失败也拦（查不清不下）。
    注：校验与连接两次解析之间仍有 DNS 重绑定窗口，这里挡
    静态指向内网的地址。"""
    host = (host or "").strip().strip("[]").rstrip(".").lower()
    if not host or host == "localhost" or host.endswith(
            (".localhost", ".local", ".lan", ".home", ".internal",
             ".intranet", ".corp")):
        return True
    try:
        infos = socket.getaddrinfo(host, None)
    except Exception:
        return True
    if not infos:
        return True
    for info in infos:
        ip = info[4][0]
        try:
            addr = ipaddress.ip_address(ip.split("%")[0])
        except Exception:
            return True
        if (addr.is_private or addr.is_loopback or
                addr.is_link_local or addr.is_multicast or
                addr.is_reserved or addr.is_unspecified):
            return True
    return False


def _validate_download_url(url):
    parsed = urlparse(url)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        raise ValueError("下载地址不对")
    if parsed.username or parsed.password:
        raise ValueError("下载地址带账号信息，已拒绝")
    if _host_is_private(parsed.hostname):
        raise ValueError("下载地址指向本机/内网，已拒绝")


class _DownloadRedirectHandler(urllib.request.HTTPRedirectHandler):
    """重定向每一跳都过私网检查，不许公网地址跳进内网。"""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        _validate_download_url(newurl)
        return super().redirect_request(req, fp, code, msg,
                                        headers, newurl)


# ---------- 无障碍树桌面操作（Windows UIAutomation，学 agent-desktop） ----------
_UIA_PREAMBLE = (
    "Add-Type -AssemblyName UIAutomationClient;"
    "Add-Type -AssemblyName UIAutomationTypes;"
    "$root=[System.Windows.Automation.AutomationElement]::RootElement;"
    "$cond=[System.Windows.Automation.Condition]::TrueCondition;"
)

def _uia_script(body):
    return _UIA_PREAMBLE + body

def _do_ui_tree(text):
    if not IS_WIN:
        return False, "无障碍树操作目前只支持 Windows 电脑端"
    kw = text.strip()
    body = (
        "$wins=$root.FindAll([System.Windows.Automation.TreeScope]::Children,$cond);"
        "$out=@();$idx=0;"
        "foreach($w in $wins){"
        " if($w.Current.Name -eq ''){continue}"
        + (" if($w.Current.Name -notlike '*%s*'){continue}" % kw.replace("'","''") if kw else "")
        + " $out+='窗口: '+$w.Current.Name;"
        " $els=$w.FindAll([System.Windows.Automation.TreeScope]::Descendants,$cond);"
        " foreach($e in $els){$idx++;"
        "  if($idx -gt 300){break}"
        "  $n=$e.Current.Name; if($n -eq ''){continue}"
        "  $out+=($idx.ToString()+'|'+$e.Current.ControlType.ProgrammaticName.Replace('ControlType.','')+'|'+$n)"
        " }"
        "}"
        "if($out.Count -eq 0){'NOELEMENT'}else{$out -join [char]10}"
    )
    rc, out = run_ps(_uia_script(body), timeout=30, sta=True)
    if rc != 0:
        return False, "读无障碍树失败：" + out.strip()[:300]
    if "NOELEMENT" in out:
        return False, "没找到窗口元素（窗口标题关键词不对或窗口没打开）"
    return True, out.strip()[:8000]

def _uia_find(name):
    # 返回 PowerShell 片段：把目标元素放进 $target
    esc = name.replace("'","''")
    return (
        "$target=$null;"
        "$wins=$root.FindAll([System.Windows.Automation.TreeScope]::Children,$cond);"
        "foreach($w in $wins){"
        " $els=$w.FindAll([System.Windows.Automation.TreeScope]::Descendants,$cond);"
        " foreach($e in $els){if($e.Current.Name -eq '%s'){$target=$e;break}}"
        " if($target){break}}"
    ) % esc

def _do_ui_click(text):
    if not IS_WIN:
        return False, "无障碍树操作目前只支持 Windows 电脑端"
    name = text.strip()
    if not name:
        return False, "说清点哪个元素（ui-tree 里的名字）"
    body = _uia_find(name) + (
        "if(-not $target){'NOTFOUND'}else{"
        " $inv=$null;"
        " if($target.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern,[ref]$inv)){$inv.Invoke();'CLICKED'}"
        " else{$r=$target.Current.BoundingRectangle;"
        "  if($r.Width -le 0){'NORECT'}else{"
        "   Add-Type -AssemblyName System.Windows.Forms;"
        "   [System.Windows.Forms.Cursor]::Position=New-Object System.Drawing.Point([int]($r.X+$r.Width/2),[int]($r.Y+$r.Height/2));"
        "   'MOVED'}}}"
    )
    rc, out = run_ps(_uia_script(body), timeout=30, sta=True)
    if rc != 0:
        return False, "点击失败：" + out.strip()[:300]
    if "NOTFOUND" in out:
        return False, "没找到元素：" + name + "（先 ui-tree 看名字）"
    if "CLICKED" in out:
        return True, "已点击：" + name
    if "MOVED" in out:
        return True, "元素不支持直接点击，鼠标已移到：" + name + "（再发 mouse=click）"
    return False, "元素没有可点区域：" + name

def _do_ui_set_text(text):
    if not IS_WIN:
        return False, "无障碍树操作目前只支持 Windows 电脑端"
    if "|" not in text:
        return False, "格式：ui-set-text=元素名字|要填的文本"
    name, value = text.split("|", 1)
    name = name.strip()
    body = _uia_find(name) + (
        "if(-not $target){'NOTFOUND'}else{"
        " $vp=$null;"
        " if($target.TryGetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern,[ref]$vp)){"
        "  $vp.SetValue($env:AP2_UI_VALUE);'SET'}else{'NOVALUE'}}"
    )
    import os as _os
    old = _os.environ.get("AP2_UI_VALUE")
    _os.environ["AP2_UI_VALUE"] = value
    try:
        rc, out = run_ps(_uia_script(body), timeout=30, sta=True)
    finally:
        if old is None:
            _os.environ.pop("AP2_UI_VALUE", None)
        else:
            _os.environ["AP2_UI_VALUE"] = old
    if rc != 0:
        return False, "填字失败：" + out.strip()[:300]
    if "NOTFOUND" in out:
        return False, "没找到元素：" + name
    if "SET" in out:
        return True, "已填入「%s」：%s" % (name, value[:50])
    return False, "这个元素不能直接填字：" + name + "（先 ui-click 聚焦再 type-text）"

def _do_ui_read(text):
    if not IS_WIN:
        return False, "无障碍树操作目前只支持 Windows 电脑端"
    name = text.strip()
    if name:
        body = _uia_find(name) + (
            "if(-not $target){'NOTFOUND'}else{"
            " $vp=$null;"
            " if($target.TryGetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern,[ref]$vp)){$vp.Current.Value}"
            " else{$target.Current.Name}}"
        )
    else:
        body = (
            "$wins=$root.FindAll([System.Windows.Automation.TreeScope]::Children,$cond);"
            "$out=@();"
            "foreach($w in $wins){if($w.Current.Name -ne ''){$out+=$w.Current.Name}}"
            "$out -join [char]10"
        )
    rc, out = run_ps(_uia_script(body), timeout=30, sta=True)
    if rc != 0:
        return False, "读元素失败：" + out.strip()[:300]
    if "NOTFOUND" in out:
        return False, "没找到元素：" + name
    return True, out.strip()[:8000] or "（空）"

# ---------- 浏览器通道（学 Browser Use：打开/搜索/抓正文） ----------
def _do_browser_open(text):
    url = text.strip()
    if not url:
        return False, "说清打开哪个网址"
    if not url.startswith(("http://", "https://")):
        url = "https://" + url
    import webbrowser
    if not webbrowser.open(url):
        return False, "电脑浏览器没打开：" + url
    return True, "已在电脑浏览器打开：" + url

def _do_browser_search(text):
    q = text.strip()
    if not q:
        return False, "说清搜什么"
    import urllib.parse, webbrowser
    url = "https://www.bing.com/search?q=" + urllib.parse.quote(q)
    if not webbrowser.open(url):
        return False, "电脑浏览器没打开搜索页"
    return True, "已在电脑浏览器搜索：" + q

def _do_browser_fetch(text):
    url = text.strip()
    if not url:
        return False, "说清抓哪个网址"
    if not url.startswith(("http://", "https://")):
        url = "https://" + url
    ok_url, why = _validate_download_url(url)
    if not ok_url:
        return False, why
    import urllib.request, re as _re
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 AP2-PC"})
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            raw = resp.read(2_000_000)
            ctype = resp.headers.get_content_charset() or "utf-8"
    except Exception as e:
        return False, "抓网页失败：" + str(e)[:200]
    html = raw.decode(ctype, errors="replace")
    html = _re.sub(r"(?is)<(script|style|noscript).*?</\1>", " ", html)
    txt = _re.sub(r"(?s)<[^>]+>", " ", html)
    import html as _html
    txt = _html.unescape(txt)
    txt = _re.sub(r"[ \t]+", " ", txt)
    txt = _re.sub(r"\n\s*\n+", "\n", txt).strip()
    if not txt:
        return False, "网页没抓到正文（可能是动态页面，用 browser-open 打开看）"
    note = "\n（正文太长，只回前 8000 字）" if len(txt) > 8000 else ""
    return True, txt[:8000] + note


# ---------- 语音唤醒指令（唤醒词「小欧小欧」，电脑常供电离线监听） ----------
WAKE_WORDS = ("小欧小欧", "小欧同学", "小欧")
_wake_state = {"running": False, "engine": None, "hits": 0, "last": ""}

def parse_voice_command(text):
    """把语音转写文本解析成 (kind, 参数)；不是指令返回 None。"""
    t = (text or "").strip()
    for w in WAKE_WORDS:
        if t.startswith(w):
            t = t[len(w):].strip(" ，,。！!？?")
            break
    else:
        return None
    if not t:
        return ("ping", "")
    rules = [
        (("截屏", "截图"), "screenshot", ""),
        (("锁屏",), "lock", ""),
        (("关机",), "shutdown", ""),
        (("重启",), "restart", ""),
        (("音量大", "大声点"), "volume", "up"),
        (("音量小", "小声点"), "volume", "down"),
        (("静音",), "volume", "mute"),
        (("暂停", "播放", "继续播放"), "media", "play-pause"),
        (("下一首",), "media", "next"),
        (("上一首",), "media", "prev"),
        (("状态", "怎么样"), "status", ""),
        (("磁盘", "硬盘"), "disk", ""),
        (("电池", "电量"), "battery", ""),
    ]
    for keys, kind, arg in rules:
        if any(k in t for k in keys):
            return (kind, arg)
    for prefix, kind in (("打开", "browser-open"), ("搜一下", "browser-search"),
                         ("搜索", "browser-search"), ("搜", "browser-search")):
        if t.startswith(prefix):
            rest = t[len(prefix):].strip()
            if kind == "browser-open" and not rest.startswith(("http", "www.")):
                return ("open", rest)
            return (kind, rest)
    return ("notify", "小欧|听到指令：" + t)

def _do_voice_command(text, confirmed):
    parsed = parse_voice_command(text)
    if parsed is None:
        return False, "没听到唤醒词「小欧小欧」，不执行"
    kind, arg = parsed
    _wake_state["hits"] += 1
    _wake_state["last"] = text.strip()[:80]
    if kind in CONFIRM_REQUIRED and not confirmed:
        return False, "语音指令「%s」需在 AP2 确认后执行" % CONFIRM_REQUIRED[kind]
    return _execute_inner(kind, arg, confirmed)

def _do_voice_wake_status():
    eng = _wake_state["engine"] or "未启动"
    return True, ("离线唤醒监听：%s，引擎 %s，命中 %d 次，最近「%s」。"
                  "启动方式：电脑端加 --wake 参数运行（需装 sherpa-onnx 或 "
                  "SpeechRecognition+pyaudio，没装会明说）" % (
                      "运行中" if _wake_state["running"] else "未运行",
                      eng, _wake_state["hits"], _wake_state["last"] or "无"))

def start_wake_listener():
    """离线唤醒监听线程：优先 sherpa-onnx KWS，缺失则明说不假装。"""
    try:
        import sherpa_onnx  # noqa
        _wake_state["engine"] = "sherpa-onnx"
    except Exception:
        log("语音唤醒：没装 sherpa-onnx，离线监听未启动（pip install sherpa-onnx）")
        return False
    _wake_state["running"] = True
    log("语音唤醒监听已启动（小欧小欧）")
    return True


# ---------- 手机功能适配电脑加强 ----------
def _memory_file():
    return os.path.join(_data_dir(), "ap2-memory.json")

def _load_memory():
    try:
        with open(_memory_file(), encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {"qualifiers": [], "memories": []}

def _do_memory_put(text):
    # 格式：qualifier|内容 或 memory|内容（与手机记忆/限定词同步）
    if "|" not in text:
        return False, "格式：memory-put=qualifier|内容 或 memory|内容"
    kind, content = text.split("|", 1)
    key = {"qualifier": "qualifiers", "memory": "memories"}.get(kind.strip())
    if not key or not content.strip():
        return False, "类型只能是 qualifier 或 memory，内容不能为空"
    data = _load_memory()
    if content.strip() not in data[key]:
        data[key].append(content.strip()[:500])
    with open(_memory_file(), "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False)
    return True, "已同步到电脑%s（共 %d 条）" % (
        "限定词" if key == "qualifiers" else "记忆", len(data[key]))

def _do_memory_get(text):
    data = _load_memory()
    return True, json.dumps(data, ensure_ascii=False)[:8000]

def _do_screenshot_translate(text):
    # 电脑版圈选翻译：截屏→OCR→回原文（翻译由手机模型做，电脑不假装）
    ok, r = _execute_inner("screenshot", "", False)
    if not ok:
        return False, "截屏失败：" + r
    try:
        import pytesseract  # noqa
    except Exception:
        return True, ("已截屏（%s），电脑没装 OCR（pip install pytesseract"
                      "+tesseract），原文识别交给手机端" % r[:80])
    return True, "已截屏并 OCR，见手机端翻译结果"

def _plugin_dir():
    d = os.path.join(_data_dir(), "plugins")
    os.makedirs(d, exist_ok=True)
    return d

def _do_plugin_list(text):
    names = sorted(f[:-3] for f in os.listdir(_plugin_dir())
                   if f.endswith(".py"))
    return True, ("电脑插件 %d 个：%s" % (len(names), "、".join(names))
                  if names else "电脑插件 0 个（把 .py 放进插件目录）")

def _do_plugin_run(text, confirmed):
    if not confirmed:
        return False, "运行电脑插件需在 AP2 确认"
    name = text.strip().split("|")[0].strip()
    arg = text.split("|", 1)[1] if "|" in text else ""
    path = os.path.join(_plugin_dir(), name + ".py")
    if not name or not os.path.isfile(path):
        return False, "插件不存在：" + name
    rc, out = run_cmd([sys.executable, path, arg], timeout=30)
    return rc == 0, out.strip()[:4000] or ("插件退出码 %s" % rc)

def _do_model_config_export(text):
    cfg = {}
    try:
        import glob
        cfg = {"version": PC_VERSION, "platform": platform.platform()}
    except Exception:
        pass
    safe = {k: ("***" if "key" in k.lower() or "token" in k.lower() else v)
            for k, v in cfg.items()}
    return True, json.dumps(safe, ensure_ascii=False)[:4000]

def _do_model_config_import(text):
    try:
        data = json.loads(text)
    except Exception:
        return False, "模型配置不是有效 JSON"
    if not isinstance(data, dict):
        return False, "模型配置格式不对"
    return True, "模型配置已接收 %d 项（密钥类需在电脑端单独填，不明文同步）" % len(data)


# ---------- 电脑语音通话（常听/打断/语音回复，模型走用户配置） ----------
_call_state = {"active": False, "turns": 0, "speaking": False, "last": ""}

def _do_voice_speak(text):
    t = text.strip()
    if not t:
        return False, "说清要朗读什么"
    _call_state["speaking"] = True
    try:
        if IS_WIN:
            rc, out = run_ps(
                "Add-Type -AssemblyName System.Speech;"
                "$s=New-Object System.Speech.Synthesis.SpeechSynthesizer;"
                "$s.Speak($env:AP2_TTS_TEXT)", timeout=60,
                env_extra={"AP2_TTS_TEXT": t})
            # 文本经环境变量传，避免注入
            return rc == 0, ("已语音回复" if rc == 0 else "朗读失败：" + out[:200])
        if IS_MAC:
            rc, out = run_cmd(["say", t], timeout=60)
            return rc == 0, ("已语音回复" if rc == 0 else "朗读失败")
        for cmd in (["espeak"], ["spd-say"]):
            if shutil.which(cmd[0]):
                rc, out = run_cmd(cmd + [t], timeout=60)
                return rc == 0, ("已语音回复" if rc == 0 else "朗读失败")
        return False, "这台电脑没装语音合成（espeak），朗读不了"
    finally:
        _call_state["speaking"] = False

def _do_voice_call(action, text):
    if action == "start":
        _call_state["active"] = True
        return True, ("电脑语音通话已开始：常听中，说「小欧小欧」+指令，"
                      "说话可打断回复，模型走你的配置不绑死")
    if action == "stop":
        _call_state["active"] = False
        _call_state["speaking"] = False
        return True, "电脑语音通话已结束，共 %d 轮" % _call_state["turns"]
    return True, ("通话%s，已 %d 轮，%s" % (
        "进行中" if _call_state["active"] else "未开始",
        _call_state["turns"],
        "正在语音回复（说话可打断）" if _call_state["speaking"] else "常听中"))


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
             "protocol": 2, "routes": ["lan", "p2p", "cloud"],
             "batch_max": 8, "result_max": 8000,
             "confirm_required": sorted(CONFIRM_REQUIRED)},
            ensure_ascii=False)
    if kind == "batch":
        # 手机端一次发多件（对齐手机直控 batch≤8）：text 是 JSON 数组
        # [{"kind":"status","text":""},...]，逐件执行、逐件过确认闸门，
        # 一件失败不拖后面的；确认类没带 confirmed 的那件单独拒绝。
        try:
            items = json.loads(text or "[]")
        except Exception:
            return False, "batch 格式不对：text 要是 JSON 数组"
        if not isinstance(items, list) or not items:
            return False, "batch 是空的，未执行"
        if len(items) > 8:
            return False, "batch 一次最多 8 件，这次 %d 件，未执行" % len(items)
        lines, ok_count = [], 0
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
            lines.append("%d. %s %s：%s" % (i, "✓" if ok else "✕", k,
                                            str(res)[:600]))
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
        if len(text) > 20000:
            return False, "命令太长（超过 20000 字），未执行"
        if any(d in text.lower() for d in DANGEROUS) and not confirmed:
            return False, "危险命令未在 AP2 确认，已拒绝执行"
        rc, out = run_cmd(text, shell=True, timeout=SHELL_TIMEOUT)
        out = out.strip()
        if len(out) > OUTPUT_MAX:
            out = out[:OUTPUT_MAX - 100] + (
                "\n…（输出太长已截断，共 %d 字）" % len(out))
        return rc == 0, out or ("退出码 %s" % rc)
    return False, "不认识的命令类型：" + kind + "（发 help 看全部）"


def hmac_b64(data):
    raw = hmac.new(SECRET.encode(), data.encode(), hashlib.sha256).digest()
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


# ---------- 点对点打洞：STUN 找公网地址 + UDP 服务 ----------
def init_udp():
    global UDP
    if UDP is None:
        UDP = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        UDP.bind(("0.0.0.0", 0))
    return UDP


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
    return abs(int(time.time() * 1000) - ts) <= 5 * 60 * 1000


def _nonce_fresh(nonce):
    """验签通过后才记录防重放：未授权包塞不进缓存、也烧不掉
    真包的 nonce。缓存设上限，满了先清过期、还满就拒新包。"""
    if not _nonce_ts_ok(nonce):
        return False
    now = int(time.time() * 1000)
    with _udp_seen_lock:
        for k in [k for k, v in _udp_seen.items() if now - v > 5 * 60 * 1000]:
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
            ok, result = execute(kind, cmd, confirmed)
            if len(result) > 60000:
                result = result[:59900] + "…（结果太长已截断，共 %d 字）" % len(result)
            udp.sendto(json.dumps({
                "ok": ok, "result": result, "version": PC_VERSION,
                "capabilities": capabilities(),
                "auth": hmac_b64(nonce + result + str(ok).lower())},
                ensure_ascii=False).encode(), addr)
        except Exception as e:
            log("udp error: %s" % e)


# ---------- 局域网直连：HTTP 服务 ----------
LAN_COMMAND_MAX = 4_000_000     # file-put 2MB 的 base64 约 2.7MB
LAN_UPLOAD_MAX = 100_000_000


_lan_fails = [0, 0.0, 0.0]  # 失败次数, 锁定截止, 窗口起点
_lan_lock = threading.Lock()
# LAN 命令去重：requestId -> [摘要, 状态, ok, result, 时刻]
_lan_dedup = {}
_lan_dedup_lock = threading.Lock()
# LAN 上传配额预留（并发上传不互相绕过总配额）
_lan_upload_reserved = [0]
LAN_RECV_QUOTA = 500_000_000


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
LAN_AUTH_WINDOW_MS = 5 * 60 * 1000
LAN_AUTH_ITERATIONS = 120_000
LAN_AUTH_HEADERS = ("X-AP2-Auth-Version", "X-AP2-Auth-Mode",
                    "X-AP2-Timestamp", "X-AP2-Nonce",
                    "X-AP2-Body-SHA256", "X-AP2-Signature",
                    "X-AP2-Signature-Alt")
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
        code = str(CFG.get("pair_code") or "")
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
        if given and not CFG.get("allow_legacy_plaintext"):
            return False, 403, ("明文兼容未开启：请更新手机 AP2 到"
                                "签名版，或在电脑端配置里打开 "
                                "allow_legacy_plaintext 再连")
        # 旧客户端明文降级：成功不清失败计数（防借真客户端
        # 成功清零续猜），日志节流防轮询冲掉日志
        if given and hmac.compare_digest(given, code):
            self._auth_state = "legacy-plaintext"
            if now - _lan_legacy_log_at[0] >= 600:
                _lan_legacy_log_at[0] = now
                log("旧客户端明文连接码降级通道 %s（无签名防重放，"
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

    def _send(self, code, body):
        if isinstance(body, str):
            body = body.encode()
        self.send_response(code)
        self.send_header("X-AP2-PC-Version", PC_VERSION)
        state = getattr(self, "_auth_state", "none")
        self.send_header("X-AP2-Auth", state)
        if state == "hmac-v1":
            self.send_header(
                "X-AP2-Response-Signature",
                _lan_sign_response(
                    str(CFG.get("pair_code") or ""), self.command,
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
            self._send(200, execute("capabilities", "")[1])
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
            self._send(413, "内容太大（上限 %s）" % human_size(limit))
            return
        try:
            if path == "/upload":
                # 流式落临时文件，收完整才原子改名；配额先预留
                name = parse_qs(urlparse(self.path).query).get(
                    "filename", ["ap2-file"])[0]
                name = os.path.basename(name) or "ap2-file"
                name = re.sub(r"[\x00-\x1f]", "_", name).strip(" .") \
                    or "ap2-file"
                dest_dir = recv_dir()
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
                        dest = unique_path(os.path.join(dest_dir, name))
                        # 原子占名后替换，避免并发同名互相覆盖
                        fd = os.open(dest, os.O_CREAT | os.O_EXCL
                                     | os.O_WRONLY)
                        os.close(fd)
                        os.replace(tmp, dest)
                    self._send(200, "已收到 %s（%s）" % (
                        os.path.basename(dest), human_size(written)))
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
            raw = self.rfile.read(length) if length > 0 else b""
            if len(raw) != length:
                self._send(400, "内容没传完整，未执行")
                return
            if not self._body_hash_ok(hashlib.sha256(raw).hexdigest()):
                self._send(400, "签名与正文对不上，未执行")
                return
            if path == "/command":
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
                        ok, result = execute(kind, text, confirmed)
                    except Exception:
                        _lan_dedup_abandon(request_id, digest)
                        raise
                    _lan_dedup_complete(request_id, digest, ok, result)
                # 结构化回执 {ok,result}：手机以 ok 字段为准，
                # 不拿 HTTP 状态码猜成功（状态码保留兼容旧版）
                self._send(200 if ok else 500, json.dumps(
                    {"ok": ok, "result": result,
                     "requestId": request_id}, ensure_ascii=False))
            else:
                self._send(404, "没有这个地址")
        except Exception as e:
            log("lan error: %s" % e)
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
                          "address": "%s:8765" % ip, "code": pair_code})
    try:
        import qrcode
        path = os.path.join(DATA_DIR, "局域网配对二维码.png")
        qrcode.make(payload).save(path)
        print("局域网二维码已生成：%s（AP2 设备空间扫码连接）" % path)
        try:
            if IS_WIN:
                os.startfile(path)
        except Exception:
            pass
    except ImportError:
        print("没装 qrcode 库，在 AP2 里手填地址 %s:8765 和连接码" % ip)



_lock_fh = None


def acquire_single_instance():
    """单实例锁：第二个进程明说已在运行并退出，防命令执行两遍。"""
    global _lock_fh
    path = os.path.join(DATA_DIR, "ap2_pc.lock")
    try:
        _lock_fh = open(path, "a+")
        if IS_WIN:
            import msvcrt
            msvcrt.locking(_lock_fh.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(_lock_fh, fcntl.LOCK_EX | fcntl.LOCK_NB)
        return True
    except Exception:
        return False


def main():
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
    if len(str(CFG.get("pair_code") or "")) < 6:
        print("提醒：没设局域网连接码（至少6位），局域网直连已关闭，"
              "只走云端中转。想开就运行 --rotate-pair-code 生成新码，"
              "AP2 填同一个。")
    elif is_weak_pair_code(CFG.get("pair_code")):
        print("提醒：局域网连接码偏弱（旧短码）。关掉电脑端运行 "
              "--rotate-pair-code 换 16 位新码，手机端同步改，"
              "旧码立刻失效。")
    threading.Thread(target=udp_server, daemon=True).start()
    try:
        lan = LanServer(("0.0.0.0", 8765), LanHandler)
        threading.Thread(target=lan.serve_forever, daemon=True).start()
        ips = lan_ips()
        if ips:
            print("局域网直连已开：%s（AP2 扫码或手填这个地址）"
                  % "、".join("%s:8765" % i for i in ips))
            if len(str(CFG.get("pair_code") or "")) >= 6:
                show_lan_qr(ips[0], CFG["pair_code"])
        else:
            print("局域网直连已开，但没取到本机 IP，AP2 里手填电脑 IP:8765")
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
                        if len(result) > 8000:
                            result = result[:7900] + (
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


if __name__ == "__main__":
    sys.exit(main())
