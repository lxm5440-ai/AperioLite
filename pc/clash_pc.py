#!/usr/bin/env python3
# AP 电脑端内置 Clash（精简版：只要能上网）。
# 核心随电脑端包内置（clash-core/mihomo-windows-amd64.zip，离线解包即用），
# 在线下载只作更新/兜底——没代理时 GitHub 可能下不动，不能当主路径。
# 订阅链接只存本机 clash/clash_config.json，不回显、不进日志。
# 功能只有：填/改订阅、更新订阅、本地导入配置文件、启动/停止、
# 系统代理开关（存原值、停止恢复）、测连通。不做节点管理/规则编辑。
import getpass
import gzip
import hashlib
import io
import json
import os
import platform
import re
import secrets
import shutil
import socket
import subprocess
import sys
import time
import urllib.request
import urllib.error
import zipfile
from urllib.parse import urlparse

IS_WIN = os.name == "nt"
HERE = os.path.dirname(os.path.abspath(
    sys.executable if getattr(sys, "frozen", False) else __file__))
def _bundled_core_zip():
    # 打包 exe（PyInstaller onefile）时核心包在临时解压目录 _MEIPASS，
    # 源码运行时在同目录 clash-core/；两个位置都找
    candidates = []
    meipass = getattr(sys, "_MEIPASS", None)
    if meipass:
        candidates.append(os.path.join(
            meipass, "clash-core", "mihomo-windows-amd64.zip"))
    candidates.append(os.path.join(
        HERE, "clash-core", "mihomo-windows-amd64.zip"))
    for path in candidates:
        if os.path.isfile(path):
            return path
    return candidates[-1]


BUNDLED_CORE_ZIP = _bundled_core_zip()
CORE_API = ("https://api.github.com/repos/MetaCubeX/mihomo"
            "/releases/latest")
DEFAULT_PORT = 7890
CONTROLLER_PORT = 19090
SUB_MAX = 10_000_000
CORE_MAX = 150_000_000

HELP = """电脑 Clash（代理上网，精简版）用法：
  python ap2_pc.py --clash setup     首次设置：解包内置核心+填订阅+启动
  python ap2_pc.py --clash status    看状态
  python ap2_pc.py --clash start     启动（本地代理 127.0.0.1:7890）
  python ap2_pc.py --clash stop      停止（系统代理自动恢复原样）
  python ap2_pc.py --clash update    更新订阅
  python ap2_pc.py --clash import 文件路径   本地导入订阅配置文件（拉取失败时用）
  python ap2_pc.py --clash test      测连通（经代理测谷歌+看出口）
  python ap2_pc.py --clash proxy-on  开系统代理（先存原值）
  python ap2_pc.py --clash proxy-off 关系统代理（恢复原值）
  python ap2_pc.py --clash update-core  在线更新核心（兜底，没代理可能下不动）
订阅链接只在这台电脑上填、只存本机，不发给手机、不进日志。"""


def _default_data_dir():
    env = os.environ.get("AP2_PC_DATA_DIR")
    if env:
        return env
    if getattr(sys, "frozen", False):
        if IS_WIN:
            base = os.environ.get("APPDATA") or os.path.expanduser("~")
            return os.path.join(base, "AP2-PC")
        return os.path.join(os.path.expanduser("~"), ".ap2-pc")
    return HERE


def mask_url(url):
    """订阅链接只露域名，路径/参数全是秘密不回显。"""
    try:
        host = urlparse(url or "").hostname or ""
    except Exception:
        host = ""
    return (host + "/…（链接已隐藏）") if host else "（未填）"


def validate_subscription_text(text):
    """订阅内容粗验：要有 proxies 节点列表。返回 (ok, 节点数或原因)。"""
    if not text or not text.strip():
        return False, "订阅内容是空的"
    if len(text.encode("utf-8", "ignore")) > SUB_MAX:
        return False, "订阅文件太大（超过 10MB），不像正常订阅"
    head = text[:2000].lower()
    if "<html" in head or "<!doctype" in head:
        return False, "拉到的不是订阅配置，是网页（链接可能填错或要登录）"
    if not re.search(r"(?m)^proxies\s*:", text):
        return False, "订阅里没有 proxies（节点列表），不是 Clash 订阅配置"
    # 节点数粗数：只数 proxies 段里 - name:（分组名不算）
    m = re.search(r"(?m)^proxies\s*:.*$", text)
    body = text[m.end():] if m else text
    body = re.split(r"(?m)^[A-Za-z][\w-]*\s*:", body, maxsplit=1)[0]
    count = len(re.findall(r"(?m)^\s*-\s*\{?\s*name\s*:", body))
    if count == 0:
        count = len(re.findall(r"(?m)^\s*name\s*:", body))
    return True, count


# 内置国内域名直连（离线打底）：规则集没下下来时常用国内站也不绕代理
CN_DIRECT_SUFFIXES = tuple(
    'cn local lan home.arpa baidu.com hao123.com qq.com tencent.com wechat.com taobao.com tmall.com alipay.com aliyun.com alibabacloud.com jd.com bilibili.com douyin.com toutiao.com 163.com 126.com weibo.com zhihu.com csdn.net gitee.com 360.com so.com sogou.com 2345.com iqiyi.com youku.com kuaishou.com xiaohongshu.com pinduoduo.com meituan.com dianping.com amap.com mi.com xiaomi.com huawei.com honor.com vivo.com oppo.com lenovo.com ctrip.com 12306.com jsdelivr.net'.split())
DIRECT_EXACT = ("www.msftconnecttest.com", "www.msftncsi.com",
                "captive.apple.com")
RULESET_BASE = "https://cdn.jsdelivr.net/gh/Loyalsoldier/clash-rules@release"


def build_config_text(port, controller_port, secret):
    """真规则模式：国内直连、国外走代理。局域网段 + 内置国内域名
    （离线打底）+ 在线规则集（direct 域名/cncidr 国内 IP，每天
    更新）。不用 GEOIP/GEOSITE，免得首次启动下 geo 数据离线
    起不来；规则集下不动时内置域名先顶着。"""
    cn = "\n".join("  - DOMAIN-SUFFIX,%s,DIRECT" % x
                    for x in CN_DIRECT_SUFFIXES)
    exact = "\n".join("  - DOMAIN,%s,DIRECT" % x
                       for x in DIRECT_EXACT)
    head = [
        'mixed-port: %d',
        'allow-lan: false',
        'bind-address: 127.0.0.1',
        'mode: rule',
        'log-level: info',
        'ipv6: false',
        'external-controller: 127.0.0.1:%d',
        "secret: '%s'",
        'proxy-providers:',
        '  ap-sub:',
        '    type: file',
        '    path: ./subscription.yaml',
        '    health-check:',
        '      enable: true',
        '      url: https://www.gstatic.com/generate_204',
        '      interval: 300',
        'rule-providers:',
        '  ap-direct:',
        '    type: http',
        '    behavior: domain',
        '    format: yaml',
        '    url: "%s/direct.txt"',
        '    path: ./ruleset/direct.yaml',
        '    interval: 86400',
        '  ap-cncidr:',
        '    type: http',
        '    behavior: ipcidr',
        '    format: yaml',
        '    url: "%s/cncidr.txt"',
        '    path: ./ruleset/cncidr.yaml',
        '    interval: 86400',
        'proxy-groups:',
        '  - name: AP上网',
        '    type: url-test',
        '    use: [ap-sub]',
        '    url: https://www.gstatic.com/generate_204',
        '    interval: 300',
        '    tolerance: 100',
        'rules:',
        '  - IP-CIDR,127.0.0.0/8,DIRECT,no-resolve',
        '  - IP-CIDR,10.0.0.0/8,DIRECT,no-resolve',
        '  - IP-CIDR,172.16.0.0/12,DIRECT,no-resolve',
        '  - IP-CIDR,192.168.0.0/16,DIRECT,no-resolve',
        '  - IP-CIDR,100.64.0.0/10,DIRECT,no-resolve',
    ]
    text = "\n".join(head) % (port, controller_port, secret,
                              RULESET_BASE, RULESET_BASE)
    tail = [exact, cn, "  - RULE-SET,ap-direct,DIRECT",
            "  - RULE-SET,ap-cncidr,DIRECT", "  - MATCH,AP上网", ""]
    return text + "\n" + "\n".join(tail)


def pick_core_asset(assets, system=None, machine=None):
    """从官方发布资产里挑本机核心：优先 compatible（兼容版，
    老 CPU 也能跑），不要 v2/v3/goXXX 等变体。"""
    system = (system or platform.system()).lower()
    machine = (machine or platform.machine()).lower()
    arch = {"amd64": "amd64", "x86_64": "amd64",
            "arm64": "arm64", "aarch64": "arm64"}.get(machine)
    if not arch or system not in ("windows", "linux", "darwin"):
        return None
    ext = "zip" if system in ("windows", "darwin") else "gz"
    pats = [
        r"^mihomo-%s-%s-compatible-v[\d.]+\.%s$" % (system, arch, ext),
        r"^mihomo-%s-%s-v[\d.]+\.%s$" % (system, arch, ext),
    ]
    for pat in pats:
        for a in assets or []:
            if re.match(pat, str(a.get("name") or "")):
                return a
    return None


def _chmod_private(path):
    try:
        os.chmod(path, 0o600)
    except Exception:
        pass


def _atomic_write(path, data_bytes):
    tmp = path + ".tmp-" + secrets.token_hex(4)
    with open(tmp, "wb") as f:
        f.write(data_bytes)
    os.replace(tmp, path)
    _chmod_private(path)


class WinProxyStore:
    """Windows 系统代理（注册表 HKCU Internet Settings）。"""

    KEY = r"Software\Microsoft\Windows\CurrentVersion\Internet Settings"
    NAMES = ("ProxyEnable", "ProxyServer", "ProxyOverride",
             "AutoConfigURL")

    def read(self):
        import winreg
        out = {}
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, self.KEY) as k:
            for name in self.NAMES:
                try:
                    value, _ = winreg.QueryValueEx(k, name)
                    out[name] = value
                except FileNotFoundError:
                    out[name] = None
        return out

    def write(self, values):
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, self.KEY, 0,
                            winreg.KEY_SET_VALUE) as k:
            for name in self.NAMES:
                if name not in values:
                    continue
                value = values[name]
                if value is None:
                    try:
                        winreg.DeleteValue(k, name)
                    except FileNotFoundError:
                        pass
                elif name == "ProxyEnable":
                    winreg.SetValueEx(k, name, 0, winreg.REG_DWORD,
                                      int(value))
                else:
                    winreg.SetValueEx(k, name, 0, winreg.REG_SZ,
                                      str(value))
        self._refresh()

    @staticmethod
    def _refresh():
        # 通知系统代理设置变了，浏览器不用重启就能感知
        try:
            import ctypes
            wininet = ctypes.windll.Wininet
            wininet.InternetSetOptionW(None, 39, None, 0)  # SETTINGS_CHANGED
            wininet.InternetSetOptionW(None, 37, None, 0)  # REFRESH
        except Exception:
            pass


class ClashManager:
    def __init__(self, data_dir=None, bundled_zip=None, proxy_store=None,
                 opener=None):
        self.dir = os.path.join(data_dir or _default_data_dir(), "clash")
        os.makedirs(self.dir, exist_ok=True)
        self.bundled_zip = bundled_zip or BUNDLED_CORE_ZIP
        self.cfg_path = os.path.join(self.dir, "clash_config.json")
        self.sub_path = os.path.join(self.dir, "subscription.yaml")
        self.run_cfg_path = os.path.join(self.dir, "config.yaml")
        self.pid_path = os.path.join(self.dir, "clash.pid.json")
        self.log_path = os.path.join(self.dir, "clash.log")
        self.core_path = os.path.join(
            self.dir, "mihomo.exe" if IS_WIN else "mihomo")
        self.proxy_store = proxy_store
        if self.proxy_store is None and IS_WIN:
            self.proxy_store = WinProxyStore()
        self._opener = opener  # 测试注入；None 用 urllib 默认
        self._proc = None  # 本进程拉起的核心，停时要回收防僵尸

    # ---------- 本机配置（订阅链接只存这里） ----------
    def load_cfg(self):
        try:
            with open(self.cfg_path, encoding="utf-8") as f:
                cfg = json.load(f)
            return cfg if isinstance(cfg, dict) else {}
        except Exception:
            return {}

    def save_cfg(self, cfg):
        _atomic_write(self.cfg_path,
                      json.dumps(cfg, ensure_ascii=False).encode())

    @property
    def port(self):
        try:
            return int(self.load_cfg().get("port") or DEFAULT_PORT)
        except Exception:
            return DEFAULT_PORT

    def set_subscription_url(self, url):
        url = (url or "").strip()
        parsed = urlparse(url)
        if parsed.scheme not in ("https", "http") or not parsed.hostname:
            return False, "订阅链接不对，要 https:// 开头的完整链接，未保存"
        cfg = self.load_cfg()
        cfg["subscription_url"] = url
        self.save_cfg(cfg)
        warn = "（提醒：http 明文链接，路上可能被看到，能换 https 就换）" \
            if parsed.scheme == "http" else ""
        return True, "订阅链接已存本机（%s）%s" % (mask_url(url), warn)

    # ---------- 核心：内置优先，在线只作兜底 ----------
    def ensure_core(self):
        if os.path.isfile(self.core_path) and \
                os.path.getsize(self.core_path) > 1_000_000:
            return True, "核心已就绪"
        if IS_WIN and os.path.isfile(self.bundled_zip):
            try:
                with zipfile.ZipFile(self.bundled_zip) as z:
                    members = [n for n in z.namelist()
                               if n.lower().endswith(".exe")]
                    if len(members) != 1:
                        return False, "内置核心包不对（exe 数量 %d），未解包" \
                            % len(members)
                    data = z.read(members[0])
                if len(data) < 1_000_000:
                    return False, "内置核心文件太小，像是损坏了，未解包"
                _atomic_write(self.core_path, data)
                return True, "内置核心已离线解包（不用联网）"
            except Exception as e:
                return False, "内置核心解包失败：%s" % e
        return self.download_core()

    def download_core(self):
        """在线更新/兜底：只认官方 MetaCubeX/mihomo 发布，
        有 SHA256 摘要就校验。没代理时可能下不动，失败明说。"""
        if self.is_running():
            return False, "Clash 正在运行，先停止再更新核心，未更新"
        try:
            req = urllib.request.Request(
                CORE_API, headers={"User-Agent": "AP2-PC",
                                   "Accept": "application/vnd.github+json"})
            with self._open(req, timeout=30) as r:
                release = json.load(r)
        except Exception as e:
            return False, ("连不上 GitHub 查核心更新（%s）。没开代理时"
                           "这很常见；内置核心能用就不用更新" % e)
        asset = pick_core_asset(release.get("assets"))
        if not asset:
            return False, "官方发布里没找到这台电脑能用的核心，未更新"
        url = str(asset.get("browser_download_url") or "")
        if urlparse(url).hostname != "github.com":
            return False, "核心下载地址不是 github.com，已拒绝"
        try:
            req = urllib.request.Request(
                url, headers={"User-Agent": "AP2-PC"})
            with self._open(req, timeout=120) as r:
                blob = r.read(CORE_MAX + 1)
        except Exception as e:
            return False, ("核心下载失败（%s）。没代理时 GitHub 可能"
                           "下不动，先用内置核心" % e)
        if len(blob) > CORE_MAX:
            return False, "核心文件太大，已停止下载"
        digest = str(asset.get("digest") or "")
        if digest.startswith("sha256:"):
            real = hashlib.sha256(blob).hexdigest()
            if real != digest[len("sha256:"):].lower():
                return False, "核心文件校验码对不上，已丢弃未安装"
        try:
            if asset["name"].endswith(".zip"):
                with zipfile.ZipFile(io.BytesIO(blob)) as z:
                    members = [n for n in z.namelist()
                               if os.path.basename(n).lower()
                               .startswith("mihomo")]
                    if not members:
                        return False, "下载的核心包里没有核心程序，未安装"
                    data = z.read(members[0])
            else:
                data = gzip.decompress(blob)
        except Exception as e:
            return False, "核心包解不开（%s），未安装" % e
        if len(data) < 1_000_000:
            return False, "核心文件太小，像是下坏了，未安装"
        _atomic_write(self.core_path, data)
        if not IS_WIN:
            os.chmod(self.core_path, 0o755)
        cfg = self.load_cfg()
        cfg["core_version"] = release.get("tag_name", "")
        self.save_cfg(cfg)
        return True, "核心已更新到 %s（官方发布，校验通过）" % \
            release.get("tag_name", "最新版")

    def _open(self, req, timeout=30):
        if self._opener is not None:
            return self._opener(req, timeout=timeout)
        return urllib.request.urlopen(req, timeout=timeout)

    # ---------- 订阅：拉取 / 本地导入 ----------
    def update_subscription(self):
        cfg = self.load_cfg()
        url = cfg.get("subscription_url") or ""
        if not url:
            return False, ("还没填订阅链接。在电脑上运行 "
                           "python ap2_pc.py --clash setup 填一次，"
                           "只存本机")
        try:
            req = urllib.request.Request(
                url, headers={"User-Agent": "clash.meta"})
            with self._open(req, timeout=60) as r:
                blob = r.read(SUB_MAX + 1)
        except Exception as e:
            return False, ("订阅拉取失败（%s）。机场域名一般能直连，"
                           "拉不动就用本地导入：把订阅配置文件放电脑上，"
                           "运行 --clash import 文件路径" % e)
        return self._save_subscription(blob, "订阅已更新")

    def import_subscription_file(self, path):
        path = os.path.expanduser((path or "").strip())
        if not path or not os.path.isfile(path):
            return False, "找不到这个文件：%s" % (path or "（空）")
        if os.path.getsize(path) > SUB_MAX:
            return False, "文件太大（超过 10MB），不像订阅配置，未导入"
        with open(path, "rb") as f:
            blob = f.read()
        return self._save_subscription(blob, "订阅配置已本地导入")

    def _save_subscription(self, blob, done_text):
        try:
            text = blob.decode("utf-8")
        except Exception:
            return False, "订阅内容不是文本配置，未保存（旧订阅保留）"
        ok, info = validate_subscription_text(text)
        if not ok:
            return False, info + "，未保存（旧订阅保留）"
        _atomic_write(self.sub_path, blob)
        cfg = self.load_cfg()
        cfg["subscription_updated_at"] = int(time.time())
        cfg["subscription_nodes"] = info
        self.save_cfg(cfg)
        msg = "%s（约 %d 个节点）" % (done_text, info)
        if self.is_running():
            ok2, msg2 = self.restart()
            return ok2, msg + "；" + msg2
        return True, msg

    # ---------- 启停 ----------
    def _pid_info(self):
        try:
            with open(self.pid_path, encoding="utf-8") as f:
                info = json.load(f)
            return info if isinstance(info, dict) else {}
        except Exception:
            return {}

    def is_running(self):
        pid = self._pid_info().get("pid")
        if not pid:
            return False
        try:
            pid = int(pid)
        except Exception:
            return False
        if IS_WIN:
            try:
                import ctypes
                handle = ctypes.windll.kernel32.OpenProcess(
                    0x1000, False, pid)  # PROCESS_QUERY_LIMITED_INFORMATION
                if not handle:
                    return False
                ctypes.windll.kernel32.CloseHandle(handle)
                return True
            except Exception:
                return False
        if self._proc is not None and self._proc.pid == pid:
            return self._proc.poll() is None
        try:
            os.kill(pid, 0)
        except Exception:
            return False
        # 僵尸进程 kill 探活仍成功，但其实已死
        try:
            with open("/proc/%d/stat" % pid, encoding="utf-8") as f:
                state = f.read().rsplit(") ", 1)[-1].split(" ")[0]
            if state == "Z":
                return False
        except Exception:
            pass
        return True

    def _port_open(self, port=None):
        try:
            with socket.create_connection(
                    ("127.0.0.1", port or self.port), timeout=1):
                return True
        except Exception:
            return False

    def start(self):
        if self.is_running() and self._port_open():
            return True, "Clash 已在运行（本地代理 127.0.0.1:%d）" % self.port
        ok, msg = self.ensure_core()
        if not ok:
            return False, msg
        if not os.path.isfile(self.sub_path):
            ok, msg = self.update_subscription()
            if not ok:
                return False, msg
        cfg = self.load_cfg()
        secret = cfg.get("controller_secret") or secrets.token_hex(16)
        cfg["controller_secret"] = secret
        self.save_cfg(cfg)
        _atomic_write(self.run_cfg_path, build_config_text(
            self.port, CONTROLLER_PORT, secret).encode())
        # 先让核心自己验配置，验不过不起、不假报
        try:
            check = subprocess.run(
                [self.core_path, "-t", "-d", self.dir,
                 "-f", self.run_cfg_path],
                capture_output=True, timeout=30)
        except Exception as e:
            return False, "核心跑不起来（%s），未启动" % e
        if check.returncode != 0:
            tail = (check.stdout + check.stderr).decode(
                "utf-8", "ignore")[-500:]
            return False, "订阅配置核心验不过，未启动。核心说：%s" % tail
        log_f = open(self.log_path, "ab")
        kwargs = {"cwd": self.dir, "stdout": log_f,
                  "stderr": subprocess.STDOUT,
                  "stdin": subprocess.DEVNULL}
        if IS_WIN:
            kwargs["creationflags"] = (
                subprocess.CREATE_NEW_PROCESS_GROUP
                | getattr(subprocess, "DETACHED_PROCESS", 0)
                | getattr(subprocess, "CREATE_NO_WINDOW", 0))
        else:
            kwargs["start_new_session"] = True
        try:
            proc = subprocess.Popen(
                [self.core_path, "-d", self.dir, "-f", self.run_cfg_path],
                **kwargs)
            self._proc = proc
        finally:
            log_f.close()
        _atomic_write(self.pid_path, json.dumps(
            {"pid": proc.pid, "exe": self.core_path,
             "started_at": int(time.time())}).encode())
        for _ in range(30):
            if proc.poll() is not None:
                return False, ("Clash 启动后马上退出了，看日志 %s"
                               % self.log_path)
            if self._port_open():
                return True, ("Clash 已启动，本地代理 127.0.0.1:%d。"
                              "浏览器要用就开系统代理：--clash proxy-on"
                              % self.port)
            time.sleep(0.5)
        return False, ("Clash 进程在，但代理端口 %d 没开起来，"
                       "看日志 %s" % (self.port, self.log_path))

    def stop(self):
        msgs = []
        cfg = self.load_cfg()
        if cfg.get("system_proxy_by_us"):
            ok, msg = self.set_system_proxy(False)
            msgs.append(msg)
            if not ok:
                return False, "；".join(msgs)
        if not self.is_running():
            try:
                os.remove(self.pid_path)
            except Exception:
                pass
            msgs.append("Clash 本来就没运行")
            return True, "；".join(msgs)
        pid = int(self._pid_info()["pid"])
        if IS_WIN:
            # 防 PID 被别的程序复用：先核对进程名是核心才杀
            out = subprocess.run(
                ["tasklist", "/FI", "PID eq %d" % pid, "/FO", "CSV",
                 "/NH"], capture_output=True, timeout=15)
            name = out.stdout.decode("utf-8", "ignore").lower()
            if "mihomo" not in name:
                return False, ("记录的进程号 %d 现在不是 Clash 核心，"
                               "没敢杀。手动看任务管理器" % pid)
            subprocess.run(["taskkill", "/PID", str(pid), "/T", "/F"],
                           capture_output=True, timeout=15)
        else:
            try:
                with open("/proc/%d/cmdline" % pid, "rb") as f:
                    cmdline = f.read().decode("utf-8", "ignore")
                if "mihomo" not in cmdline:
                    return False, "记录的进程号现在不是 Clash 核心，没敢杀"
            except FileNotFoundError:
                pass
            try:
                os.kill(pid, 15)
            except Exception:
                pass
        for _ in range(20):
            if not self.is_running():
                break
            time.sleep(0.25)
        if self.is_running():
            return False, "Clash 没停掉（进程 %d 还在），手动结束它" % pid
        try:
            os.remove(self.pid_path)
        except Exception:
            pass
        msgs.append("Clash 已停止")
        return True, "；".join(msgs)

    def restart(self):
        was_proxy = bool(self.load_cfg().get("system_proxy_by_us"))
        ok, msg = self.stop()
        if not ok:
            return False, "重启失败：" + msg
        ok, msg = self.start()
        if ok and was_proxy:
            ok2, msg2 = self.set_system_proxy(True)
            return ok2, msg + "；" + msg2
        return ok, msg

    # ---------- 系统代理：存原值，可恢复 ----------
    def set_system_proxy(self, on):
        if self.proxy_store is None:
            return False, ("系统代理开关目前只做 Windows；这台不是 "
                           "Windows，未改动。软件里手动填代理 "
                           "127.0.0.1:%d" % self.port)
        cfg = self.load_cfg()
        before = None
        try:
            # Snapshot current OS values before any registry write. If a write
            # or verification fails halfway, restore this exact snapshot.
            before = self.proxy_store.read()
            if on:
                if not self.is_running() or not self._port_open():
                    return False, ("Clash 还没启动，先启动再开系统代理，"
                                   "免得全电脑断网。未改动")
                if not cfg.get("system_proxy_by_us"):
                    cfg["system_proxy_backup"] = before
                desired = {
                    "ProxyEnable": 1,
                    "ProxyServer": "127.0.0.1:%d" % self.port,
                    "ProxyOverride": "<local>",
                    "AutoConfigURL": None}
                self.proxy_store.write(desired)
                actual = self.proxy_store.read()
                if any(actual.get(key) != value
                       for key, value in desired.items()):
                    raise RuntimeError("Windows 未确认写入全部代理项目")
                cfg["system_proxy_by_us"] = True
                self.save_cfg(cfg)
                return True, ("系统代理已开（127.0.0.1:%d），"
                              "原来的设置已存好，关的时候恢复" % self.port)
            backup = cfg.get("system_proxy_backup")
            if backup is None:
                return False, ("没存过原来的系统代理设置，不敢乱改。"
                               "去 Windows 设置→网络→代理里手动关")
            self.proxy_store.write(backup)
            actual = self.proxy_store.read()
            if any(actual.get(key) != value
                   for key, value in backup.items()):
                raise RuntimeError("Windows 未确认恢复全部原代理项目")
            cfg["system_proxy_by_us"] = False
            cfg.pop("system_proxy_backup", None)
            self.save_cfg(cfg)
            return True, "系统代理已关，恢复成开之前的样子"
        except Exception as e:
            rollback_note = ""
            if before is not None:
                try:
                    self.proxy_store.write(before)
                    restored = self.proxy_store.read()
                    if any(restored.get(key) != value
                           for key, value in before.items()):
                        raise RuntimeError("回读值不一致")
                    rollback_note = "；已恢复操作前设置"
                except Exception as rollback_error:
                    rollback_note = "；自动恢复也失败，请检查 Windows 代理设置：" + str(rollback_error)[:100]
            return False, "系统代理改动失败（%s）%s" % (e, rollback_note)

    # ---------- 状态 / 测连通 ----------
    def status(self):
        cfg = self.load_cfg()
        lines = []
        core = os.path.isfile(self.core_path)
        lines.append("核心：%s" % (
            "已就绪" + ("（%s）" % cfg["core_version"]
                        if cfg.get("core_version") else "（内置版）")
            if core else
            "还没解包（启动时自动解包内置核心，不用联网）"
            if IS_WIN and os.path.isfile(self.bundled_zip)
            else "没有（在线下载是兜底，没代理可能下不动）"))
        if cfg.get("subscription_url"):
            lines.append("订阅：已填（%s）" % mask_url(
                cfg["subscription_url"]))
        else:
            lines.append("订阅：还没填（电脑上 --clash setup 填）")
        if os.path.isfile(self.sub_path):
            when = cfg.get("subscription_updated_at")
            lines.append("订阅配置：已下载，约 %s 个节点%s" % (
                cfg.get("subscription_nodes", "?"),
                "，更新于 " + time.strftime(
                    "%m-%d %H:%M", time.localtime(when)) if when else ""))
        else:
            lines.append("订阅配置：还没下载/导入")
        lines.append("模式：规则（国内直连、国外走代理）")
        running = self.is_running() and self._port_open()
        lines.append("运行：%s" % (
            "正在运行，本地代理 127.0.0.1:%d" % self.port
            if running else "没运行"))
        proxy_enabled = False
        proxy_read_ok = False
        if self.proxy_store is not None:
            try:
                proxy_enabled = bool(int(
                    self.proxy_store.read().get("ProxyEnable") or 0))
                proxy_read_ok = True
            except Exception:
                pass
        if cfg.get("system_proxy_by_us") and proxy_enabled:
            lines.append("系统代理：已开启（AP 管理，停止时尝试恢复原设置）")
        elif proxy_read_ok and proxy_enabled:
            lines.append("系统代理：已开启（由 Windows/其他程序设置，AP 未接管）")
        elif proxy_read_ok:
            lines.append("系统代理：未开启")
        else:
            lines.append("系统代理：状态暂不可读取")
        return True, "\n".join(lines)

    def test_connectivity(self):
        if not self.is_running() or not self._port_open():
            return False, "Clash 没运行，先启动再测"
        proxy = "http://127.0.0.1:%d" % self.port
        opener = urllib.request.build_opener(
            urllib.request.ProxyHandler({"http": proxy, "https": proxy}))
        results = []
        google_ok = False
        try:
            req = urllib.request.Request(
                "https://www.google.com/generate_204",
                headers={"User-Agent": "AP2-PC"})
            with opener.open(req, timeout=20) as r:
                google_ok = r.status in (200, 204)
                results.append("谷歌：通（状态码 %d）" % r.status)
        except Exception as e:
            results.append("谷歌：不通（%s）" % e)
        try:
            req = urllib.request.Request(
                "https://ipinfo.io/json",
                headers={"User-Agent": "AP2-PC"})
            with opener.open(req, timeout=20) as r:
                info = json.load(r)
            results.append("出口：%s %s %s" % (
                info.get("ip", "?"), info.get("country", "?"),
                info.get("city", "")))
            if str(info.get("country", "")).upper() == "CN":
                results.append("提醒：出口显示在中国，节点可能是假的，"
                               "换订阅或更新订阅再测")
        except Exception as e:
            results.append("出口查询失败（%s），不代表代理不通" % e)
        return google_ok, "\n".join(results)

    # ---------- 统一入口（手机远程 / 本机命令行共用） ----------
    def handle(self, action):
        action = (action or "").strip()
        low = action.lower()
        aliases = {
            "status": "status", "状态": "status", "": "status",
            "start": "start", "启动": "start", "开启": "start",
            "打开": "start", "开": "start",
            "stop": "stop", "停止": "stop", "关闭": "stop", "关": "stop",
            "update": "update", "更新订阅": "update", "更新": "update",
            "test": "test", "测连通": "test", "测谷歌": "test",
            "测试": "test",
            "proxy-on": "proxy-on", "开系统代理": "proxy-on",
            "proxy-off": "proxy-off", "关系统代理": "proxy-off",
            "update-core": "update-core", "更新核心": "update-core",
            "help": "help", "帮助": "help",
        }
        # 自然说法兜底（顺序重要：先长后短）
        if low not in aliases:
            for phrase, act in (("更新订阅", "update"),
                                ("更新核心", "update-core"),
                                ("开系统代理", "proxy-on"),
                                ("关系统代理", "proxy-off"),
                                ("测", "test"), ("状态", "status"),
                                ("启动", "start"), ("开启", "start"),
                                ("打开", "start"), ("停止", "stop"),
                                ("关闭", "stop")):
                if phrase in action:
                    low = act
                    break
        act = aliases.get(low)
        if act is None:
            return False, "不认识的 Clash 操作：%s\n%s" % (action, HELP)
        if act == "help":
            return True, HELP
        if act == "status":
            return self.status()
        if act == "start":
            return self.start()
        if act == "stop":
            return self.stop()
        if act == "update":
            return self.update_subscription()
        if act == "test":
            return self.test_connectivity()
        if act == "proxy-on":
            return self.set_system_proxy(True)
        if act == "proxy-off":
            return self.set_system_proxy(False)
        if act == "update-core":
            return self.download_core()
        return False, HELP


def cli(argv, data_dir=None):
    mgr = ClashManager(data_dir=data_dir)
    args = [a for a in argv if a != "--clash"]
    action = args[0] if args else "status"
    if action == "setup":
        ok, msg = mgr.ensure_core()
        print(msg)
        if not ok:
            return 1
        if not mgr.load_cfg().get("subscription_url"):
            print("粘贴机场订阅链接（只存这台电脑，输入不显示）：")
            try:
                url = getpass.getpass("订阅链接：")
            except Exception:
                url = input("订阅链接：")
            ok, msg = mgr.set_subscription_url(url)
            print(msg)
            if not ok:
                return 1
        ok, msg = mgr.update_subscription()
        print(msg)
        if not ok:
            print("订阅拉不动时，把订阅配置文件放电脑上运行："
                  "python ap2_pc.py --clash import 文件路径")
            return 1
        ok, msg = mgr.start()
        print(msg)
        if not ok:
            return 1
        answer = input("要开系统代理吗？开了浏览器等软件自动走代理"
                       "（原来的设置会存好，停止时恢复）[y/N]：").strip()
        if answer.lower() in ("y", "yes", "是", "开"):
            ok, msg = mgr.set_system_proxy(True)
            print(msg)
            if ok:
                ok, msg = mgr.test_connectivity()
                print(msg)
        return 0
    if action == "import":
        if len(args) < 2:
            print("用法：python ap2_pc.py --clash import 订阅配置文件路径")
            return 1
        ok, msg = mgr.import_subscription_file(args[1])
        print(msg)
        return 0 if ok else 1
    if action == "set-subscription":
        try:
            url = getpass.getpass("订阅链接（输入不显示）：")
        except Exception:
            url = input("订阅链接：")
        ok, msg = mgr.set_subscription_url(url)
        print(msg)
        return 0 if ok else 1
    ok, msg = mgr.handle(action)
    print(msg)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(cli(sys.argv[1:]))
