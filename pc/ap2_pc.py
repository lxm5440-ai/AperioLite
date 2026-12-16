#!/usr/bin/env python3
# AP2 电脑端：常驻轮询云端加密队列，AP2 在外也能操控家里电脑。
# 不用 VPN、不用端口映射。速度分级：局域网直连 > 点对点打洞 > 云端中转。
# 首次运行按提示配对（粘贴 AP2 复制的配对信息，或本机生成二维码给 AP2 扫）。
# 全部 kind、text 格式、确认要求见同目录 README.md 的能力表。
import base64, hashlib, hmac, json, os, platform, re, secrets, shutil
import socket, subprocess, sys, threading, time, urllib.request, urllib.error
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

try:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
except ImportError:  # 只在真正启动中转时才必需；execute 自测可无此库导入
    AESGCM = None

PC_VERSION = "1.1"
HERE = os.path.dirname(os.path.abspath(__file__))
CONFIG = os.path.join(HERE, "ap2_pc_config.json")
IS_WIN = os.name == "nt"
IS_MAC = sys.platform == "darwin"
HOME = os.path.expanduser("~")  # 仅作默认值；运行时用 home_dir() 取最新值

# shell 里出现这些词必须先在 AP2 确认（子串匹配，宁可多确认不可漏）
DANGEROUS = ["del ", "erase ", "rm ", "rmdir", "rd /s", "format", "diskpart",
             "shutdown", "restart-computer", "stop-computer", "reg delete",
             "net user", "taskkill", "remove-item", "cipher /w", "mkfs",
             "dd if=", "bcdedit", "删除", "关机", "重启", "格式化"]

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
}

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
                HERE, "ap2_pc.log")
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


def run_cmd(cmd, timeout=20, input_text=None, shell=False, cwd=None):
    """跑命令拿 (退出码, 合并输出文本)。超时抛 TimeoutExpired。"""
    env = dict(os.environ, PYTHONIOENCODING="utf-8")
    r = subprocess.run(
        cmd, shell=shell, timeout=timeout, capture_output=True,
        input=input_text.encode("utf-8") if input_text is not None else None,
        cwd=cwd or home_dir(), env=env)
    return r.returncode, (decode_bytes(r.stdout) + decode_bytes(r.stderr))


def run_ps(script, timeout=20, input_text=None):
    """Windows PowerShell，强制 UTF-8 输出防中文乱码。"""
    full = "[Console]::OutputEncoding=[Text.Encoding]::UTF8; " + script
    return run_cmd(["powershell", "-NoProfile", "-Command", full],
                   timeout=timeout, input_text=input_text)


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
                        cfg["token"] = input(
                            "GitHub 令牌（只存本机）：").strip()
                    cfg.setdefault("pair_code", "")
                    with open(CONFIG, "w", encoding="utf-8") as f:
                        json.dump(cfg, f, ensure_ascii=False)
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
                with open(os.path.join(HERE, "配对信息.txt"), "w",
                          encoding="utf-8") as f:
                    f.write(payload)
                try:
                    import qrcode
                    qrcode.make(payload).save(
                        os.path.join(HERE, "配对二维码.png"))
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
    cfg["token"] = input("GitHub 令牌（只存本机）：").strip()
    cfg["pair_code"] = input("局域网连接码（可空，AP2 填同一个）：").strip()
    with open(CONFIG, "w", encoding="utf-8") as f:
        json.dump(cfg, f, ensure_ascii=False)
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


def http(method, url, body=None, headers=None):
    req = urllib.request.Request(url, data=body, method=method,
                                 headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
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


# ---------- 能力清单：手机端按这个显示按钮，没有的别显示 ----------
def _has_pillow():
    try:
        import PIL.ImageGrab  # noqa
        return True
    except Exception:
        return False


def capabilities():
    caps = ["ping", "status", "capabilities", "help", "list", "file-get",
            "open", "processes", "download", "file-put", "shell",
            "disk", "network", "uptime", "file-search", "zip", "unzip",
            "mkdir", "rename", "delete-file", "wake", "kill-process",
            "shutdown", "restart", "shutdown-cancel", "battery"]
    if _has_pillow():
        caps.append("screenshot")
    if IS_WIN:
        caps += ["clipboard-get", "clipboard-set", "lock", "sleep",
                 "volume", "media", "notify", "type-text", "key", "mouse",
                 "window-list"]
    elif IS_MAC:
        caps += ["clipboard-get", "clipboard-set", "lock", "sleep",
                 "volume", "notify", "type-text", "key", "window-list"]
        # macOS 鼠标/媒体键无系统命令可走，不假装支持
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
        if shutil.which("loginctl") or shutil.which("systemctl"):
            caps += ["lock", "sleep"]
    return sorted(set(caps))


HELP_TEXT = """可用命令（kind=text格式，*需在AP2确认）：
ping / status / capabilities / help
list=[目录]  file-get=文件路径(≤200KB)  open=文件/文件夹/网址/程序
clipboard-get / clipboard-set=文本  processes  screenshot
download=网址  file-put=文件名|base64(≤2MB)
volume=空(查)/0-100/up/down/mute/unmute
media=play-pause/next/prev/stop  notify=标题|内容
*type-text=文本  *key=ctrl+c 这类组合  *mouse=move x y/click/move-click x y/scroll n
window-list  *kill-process=进程名或PID
disk / battery / network / uptime
*shutdown / *restart / shutdown-cancel  *lock / *sleep
file-search=关键词 或 目录|关键词  zip=路径  unzip=zip路径
mkdir=目录  rename=旧路径|新路径  *delete-file=文件路径
wake=MAC地址（同网唤醒别的设备）
shell=命令（危险词需确认）"""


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
    out = os.path.join(recv_dir(),
                       os.path.basename(src.rstrip(os.sep)) + ".zip")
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
    os.makedirs(dest, exist_ok=True)
    dest_real = os.path.realpath(dest)
    count = 0
    for info in infos:
        target = os.path.realpath(os.path.join(dest, info.filename))
        if target != dest_real and not target.startswith(dest_real + os.sep):
            return False, "zip 里有越界路径（%s），拒绝解压" % info.filename
        if info.is_dir():
            os.makedirs(target, exist_ok=True)
            continue
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with z.open(info) as fin, open(target, "wb") as fout:
            shutil.copyfileobj(fin, fout, 1024 * 256)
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
    packet = b"\xff" * 6 + bytes.fromhex(mac.replace(":", "")) * 16
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        for port in (9, 7):
            s.sendto(packet, (broadcast, port))
    finally:
        s.close()
    return True, ("已向同网广播唤醒包（%s）。对方要在 BIOS/网卡里开好"
                  "「网络唤醒 WoL」且和这台电脑同一网络才有效" % mac)


# ---------- execute：统一入口，确认门 + 异常兜底 + 日志 ----------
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
    log("execute %s %r -> %s" % (kind, text[:80], "ok" if ok else result[:120]))
    return ok, result


def _execute_inner(kind, text, confirmed):
    if kind == "ping":
        return True, "电脑在线：%s（电脑端 v%s）" % (platform.node(), PC_VERSION)
    if kind == "capabilities":
        return True, json.dumps(
            {"version": PC_VERSION, "platform": platform.platform(),
             "node": platform.node(), "capabilities": capabilities(),
             "confirm_required": sorted(CONFIRM_REQUIRED)},
            ensure_ascii=False)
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
            webbrowser.open(target)
        elif os.path.exists(os.path.expanduser(target)):
            target = os.path.expanduser(target)
            if IS_WIN:
                os.startfile(target)
            elif IS_MAC:
                subprocess.Popen(["open", target])
            else:
                subprocess.Popen(["xdg-open", target])
        elif shutil.which(target):
            subprocess.Popen([target], cwd=home_dir())
        else:
            return False, "电脑上找不到：%s（路径或程序名不对）" % target
        return True, "电脑已打开：" + target
    if kind == "clipboard-get":
        if IS_WIN:
            rc, out = run_ps("Get-Clipboard")
            return True, (out.strip() or "电脑剪贴板是空的")[:4000]
        if IS_MAC:
            rc, out = run_cmd(["pbpaste"])
            return True, (out.strip() or "电脑剪贴板是空的")[:4000]
        for cmd in (["wl-paste"], ["xclip", "-selection", "clipboard", "-o"],
                    ["xsel", "--clipboard", "--output"]):
            if shutil.which(cmd[0]):
                rc, out = run_cmd(cmd)
                return rc == 0, (out.strip() or "电脑剪贴板是空的")[:4000]
        return False, "这台 Linux 没装 xclip/xsel/wl-clipboard，读不了剪贴板"
    if kind == "clipboard-set":
        if IS_WIN:
            run_ps("Set-Clipboard -Value $input", input_text=text)
            return True, "已写入电脑剪贴板"
        if IS_MAC:
            run_cmd(["pbcopy"], input_text=text)
            return True, "已写入电脑剪贴板"
        for cmd in (["wl-copy"], ["xclip", "-selection", "clipboard"],
                    ["xsel", "--clipboard", "--input"]):
            if shutil.which(cmd[0]):
                run_cmd(cmd, input_text=text)
                return True, "已写入电脑剪贴板"
        return False, "这台 Linux 没装 xclip/xsel/wl-clipboard，写不了剪贴板"
    if kind == "processes":
        cmd = ["tasklist"] if IS_WIN else ["ps", "aux"]
        rc, out = run_cmd(cmd)
        return True, "\n".join(out.splitlines()[:60])[:6000]
    if kind == "screenshot":
        try:
            from PIL import ImageGrab
        except ImportError:
            return False, "电脑没装 Pillow，截不了屏：pip install Pillow"
        path = os.path.join(recv_dir(), "电脑截屏-%s.jpg"
                            % time.strftime("%m%d-%H%M%S"))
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
        name = os.path.basename(urlparse(url).path) or "ap2-download"
        path = os.path.join(recv_dir(), name)
        req = urllib.request.Request(url, headers={"User-Agent": "AP2-PC"})
        total = 0
        try:
            with urllib.request.urlopen(req, timeout=30) as r, \
                    open(path, "wb") as f:
                while True:
                    chunk = r.read(1024 * 256)
                    if not chunk:
                        break
                    total += len(chunk)
                    if total > DOWNLOAD_MAX:
                        f.close()
                        os.remove(path)
                        return False, "文件太大（超过 %s），已停止下载" % (
                            human_size(DOWNLOAD_MAX))
                    f.write(chunk)
        except Exception as e:
            if os.path.exists(path):
                os.remove(path)
            return False, "电脑下载失败（已删半截文件）：" + str(e)
        return True, "电脑已下载到 %s（%s）" % (path, human_size(total))
    if kind == "file-put":
        # text = 文件名|base64（小文件）
        if "|" not in text:
            return False, "发法：文件名|base64"
        name, b64 = text.split("|", 1)
        try:
            data = base64.b64decode(b64, validate=True)
        except Exception:
            return False, "base64 内容不对"
        if len(data) > FILE_PUT_MAX:
            return False, "文件太大，远程只传 %s 内小文件" % human_size(FILE_PUT_MAX)
        path = os.path.join(recv_dir(), os.path.basename(name) or "ap2-file")
        with open(path, "wb") as f:
            f.write(data)
        return True, "电脑已收到 " + path
    if kind in ("lock", "sleep"):
        if IS_WIN:
            cmd = ("rundll32.exe user32.dll,LockWorkStation"
                   if kind == "lock" else
                   "rundll32.exe powrprof.dll,SetSuspendState 0,1,0")
            subprocess.Popen(cmd, shell=True)
            return True, "电脑已" + ("锁屏" if kind == "lock" else "睡眠")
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
    if kind == "shell":
        if not text.strip():
            return False, "命令是空的"
        if any(d in text.lower() for d in DANGEROUS) and not confirmed:
            return False, "危险命令未在 AP2 确认，已拒绝执行"
        rc, out = run_cmd(text, shell=True, timeout=SHELL_TIMEOUT)
        out = out.strip()[:OUTPUT_MAX]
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


def udp_server():
    udp = init_udp()
    while True:
        try:
            udp.settimeout(None)
            data, addr = udp.recvfrom(65535)
            text = data.decode(errors="ignore")
            if text.startswith("AP2PING "):
                parts = text.split(" ")
                if len(parts) == 3 and parts[2] == hmac_b64(parts[1]):
                    udp.sendto(("AP2PONG %s %s" % (
                        parts[1], hmac_b64(parts[1] + "pong"))).encode(),
                        addr)
                continue
            o = json.loads(text)
            nonce, kind, cmd = o["nonce"], o["kind"], o["text"]
            if o.get("auth") != hmac_b64(nonce + kind + cmd):
                continue
            ok, result = execute(kind, cmd, bool(o.get("confirmed")))
            result = result[:60000]
            udp.sendto(json.dumps({
                "ok": ok, "result": result, "version": PC_VERSION,
                "capabilities": capabilities(),
                "auth": hmac_b64(nonce + result)},
                ensure_ascii=False).encode(), addr)
        except Exception as e:
            log("udp error: %s" % e)


# ---------- 局域网直连：HTTP 服务 ----------
LAN_COMMAND_MAX = 4_000_000     # file-put 2MB 的 base64 约 2.7MB
LAN_UPLOAD_MAX = 100_000_000


class LanHandler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _auth_ok(self):
        code = CFG.get("pair_code", "")
        return not code or self.headers.get("X-AP2-Pair-Code") == code

    def _send(self, code, body):
        if isinstance(body, str):
            body = body.encode()
        self.send_response(code)
        self.send_header("X-AP2-PC-Version", PC_VERSION)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        path = urlparse(self.path).path
        if not self._auth_ok():
            self._send(403, "局域网连接码不对")
        elif path == "/ping":
            self._send(200, "电脑在线：" + platform.node())
        elif path == "/capabilities":
            self._send(200, execute("capabilities", "")[1])
        else:
            self._send(404, "没有这个地址")

    def do_POST(self):
        path = urlparse(self.path).path
        if not self._auth_ok():
            self._send(403, "局域网连接码不对")
            return
        try:
            length = int(self.headers.get("Content-Length", 0))
        except ValueError:
            length = 0
        limit = LAN_UPLOAD_MAX if path == "/upload" else LAN_COMMAND_MAX
        if length > limit:
            self._send(413, "内容太大（上限 %s）" % human_size(limit))
            return
        raw = self.rfile.read(length) if length > 0 else b""
        try:
            if path == "/command":
                try:
                    o = json.loads(raw or b"{}")
                except Exception:
                    self._send(400, "命令格式不对（要 JSON）")
                    return
                ok, result = execute(o.get("kind", "shell"),
                                     o.get("text", ""),
                                     bool(o.get("confirmed")))
                self._send(200 if ok else 500, result)
            elif path == "/upload":
                name = parse_qs(urlparse(self.path).query).get(
                    "filename", ["ap2-file"])[0]
                name = os.path.basename(name) or "ap2-file"
                dest = os.path.join(recv_dir(), name)
                with open(dest, "wb") as f:
                    f.write(raw)
                self._send(200, "已收到 %s（%s）" % (name, human_size(len(raw))))
            else:
                self._send(404, "没有这个地址")
        except Exception as e:
            log("lan error: %s" % e)
            try:
                self._send(500, "电脑端出错：" + str(e))
            except Exception:
                pass


def main():
    global CFG, SECRET
    if AESGCM is None:
        print("缺 cryptography 库，先运行：pip install cryptography")
        print("（可选：pip install Pillow qrcode，截屏和配对二维码用）")
        return 1
    CFG = load_config()
    SECRET = CFG["secret"]
    log("ap2_pc v%s start, node=%s" % (PC_VERSION, platform.node()))
    if not CFG.get("pair_code"):
        print("提醒：没设局域网连接码，同网设备都能连这台电脑。"
              "想设就改 ap2_pc_config.json 的 pair_code，AP2 填同一个。")
    threading.Thread(target=udp_server, daemon=True).start()
    try:
        lan = ThreadingHTTPServer(("0.0.0.0", 8765), LanHandler)
        threading.Thread(target=lan.serve_forever, daemon=True).start()
        print("局域网直连已开：本机地址:8765（AP2 扫码或手填）")
    except Exception as e:
        print("局域网服务没开起来（不影响云端远程）：", e)
        log("lan bind failed: %s" % e)
    print("AP2 电脑端 v%s 运行中，出门在外也能远程操控。关窗口即停止。"
          % PC_VERSION)
    done = set()
    results_cache = {}  # id -> (status, result)：上传失败重试时不重复执行
    fail_streak = 0
    while True:
        try:
            queue, sha = fetch_queue()
            now = int(time.time() * 1000)
            hb = {"id": "pc-heartbeat", "type": "heartbeat",
                  "result": platform.node(), "status": "已回传", "at": now,
                  "version": PC_VERSION, "platform": platform.platform(),
                  "capabilities": capabilities(),
                  "confirm_required": sorted(CONFIRM_REQUIRED)}
            queue = merge(queue, [hb])
            changed = True
            for item in queue:
                if item.get("type") != "pc":
                    continue
                iid = item.get("id")
                if iid in results_cache and item.get("status") == "待电脑处理":
                    item["status"], item["result"] = results_cache[iid]
                    continue
                if iid in done or item.get("status") != "待电脑处理":
                    done.add(iid)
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
                        item["result"] = result[:8000]
                        print("执行", kind, text[:60], "->", item["status"])
                except Exception as e:  # 单任务异常不拖死主循环
                    item["status"] = "执行失败"
                    item["result"] = "电脑端执行出错：" + str(e)
                    log("task %s failed: %s" % (kind, e))
                done.add(iid)
                results_cache[iid] = (item["status"], item["result"])
                if len(results_cache) > 100:
                    results_cache.pop(next(iter(results_cache)))
                changed = True
            if changed:
                push_queue(queue, sha)
            fail_streak = 0
            time.sleep(5)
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
