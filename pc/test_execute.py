#!/usr/bin/env python3
# AP2 电脑端自测：不联网、不关机/锁屏、不删真实文件。
# 危险 kind 只测「未确认被拒」；文件操作全在临时 HOME 里。
# 跑法：python3 test_execute.py   （或 python -m unittest test_execute -v）
import base64, json, os, sys, tempfile, types, unittest, zipfile
from unittest import mock

_TMP = tempfile.mkdtemp(prefix="ap2-pc-test-")
os.environ["HOME"] = _TMP
os.environ["USERPROFILE"] = _TMP  # Windows 的 expanduser 看这个
os.environ["AP2_PC_LOG"] = os.path.join(_TMP, "ap2_pc.log")
os.environ["AP2_PC_DATA_DIR"] = _TMP  # 记忆/插件别写进真实 pc 目录
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import ap2_pc  # noqa: E402


def setUpModule():
    # 与 test_lan_auth 同进程跑时后导入者会改 HOME：每模块开跑前
    # 把 HOME 切回自己的临时目录，防文件类用例串目录（曾 4 项假失败）
    os.environ["HOME"] = _TMP
    os.environ["USERPROFILE"] = _TMP
    os.environ["AP2_PC_LOG"] = os.path.join(_TMP, "ap2_pc.log")
    os.environ["AP2_PC_DATA_DIR"] = _TMP


class TestBasic(unittest.TestCase):
    def test_ping_status_help_capabilities(self):
        ok, out = ap2_pc.execute("ping", "")
        self.assertTrue(ok)
        self.assertIn(ap2_pc.PC_VERSION, out)
        ok, out = ap2_pc.execute("status", "")
        self.assertTrue(ok)
        ok, out = ap2_pc.execute("help", "")
        self.assertTrue(ok)
        self.assertIn("volume", out)
        ok, out = ap2_pc.execute("capabilities", "")
        self.assertTrue(ok)
        data = json.loads(out)
        for kind in ("disk", "network", "uptime", "file-search", "zip",
                     "wake", "delete-file"):
            self.assertIn(kind, data["capabilities"])
        self.assertIn("shutdown", data["confirm_required"])

    def test_unknown_kind(self):
        ok, out = ap2_pc.execute("no-such-kind", "")
        self.assertFalse(ok)
        self.assertIn("help", out)

    def test_info_kinds(self):
        for kind in ("disk", "battery", "network", "uptime"):
            ok, out = ap2_pc.execute(kind, "")
            self.assertTrue(ok, kind + ": " + out)
            self.assertTrue(out.strip())
        # window-list 在无 wmctrl/xdotool 的 Linux 上应明说不支持
        ok, out = ap2_pc.execute("window-list", "")
        self.assertIsInstance(ok, bool)
        self.assertTrue(out.strip())

    def test_decode_gbk(self):
        self.assertEqual(ap2_pc.decode_bytes("中文输出".encode("gbk")),
                         "中文输出")
        self.assertEqual(ap2_pc.decode_bytes("中文".encode("utf-8")), "中文")


class TestConfirmGate(unittest.TestCase):
    def test_dangerous_kinds_rejected_without_confirm(self):
        cases = [("type-text", "hello"), ("key", "ctrl+c"),
                 ("mouse", "click"), ("kill-process", "notepad"),
                 ("shutdown", ""), ("restart", ""),
                 ("delete-file", os.path.join(_TMP, "x.txt")),
                 ("lock", ""), ("sleep", ""),
                 ("service-control", "stop|ssh"),
                 ("trash-file", os.path.join(_TMP, "x.txt"))]
        for kind, text in cases:
            ok, out = ap2_pc.execute(kind, text, confirmed=False)
            self.assertFalse(ok, kind)
            self.assertIn("未在 AP2 确认", out, kind)

    def test_shell_dangerous_rejected(self):
        ok, out = ap2_pc.execute("shell", "rm -rf /tmp/ap2-nope")
        self.assertFalse(ok)
        self.assertIn("确认", out)

    def test_kill_protected_and_missing(self):
        ok, out = ap2_pc.execute("kill-process", "svchost", confirmed=True)
        self.assertFalse(ok)
        self.assertIn("关键进程", out)
        ok, out = ap2_pc.execute("kill-process", "ap2nope123",
                                 confirmed=True)
        self.assertFalse(ok)  # 没这个进程，明说而不是假装成功
        ok, out = ap2_pc.execute("kill-process", str(os.getpid()),
                                 confirmed=True)
        self.assertFalse(ok)


class TestArgValidation(unittest.TestCase):
    def test_volume_media_notify_args(self):
        ok, _ = ap2_pc.execute("volume", "999")
        self.assertFalse(ok)
        ok, _ = ap2_pc.execute("volume", "loud")
        self.assertFalse(ok)
        ok, _ = ap2_pc.execute("media", "rewind")
        self.assertFalse(ok)
        ok, _ = ap2_pc.execute("notify", "标题|")
        self.assertFalse(ok)

    def test_mouse_args(self):
        ok, _ = ap2_pc.execute("mouse", "move a b", confirmed=True)
        self.assertFalse(ok)
        ok, _ = ap2_pc.execute("mouse", "teleport 1 2", confirmed=True)
        self.assertFalse(ok)

    def test_wake_mac_and_mock_send(self):
        ok, _ = ap2_pc.execute("wake", "not-a-mac")
        self.assertFalse(ok)
        sent = []

        class FakeSock:
            def setsockopt(self, *a):
                pass

            def sendto(self, packet, addr):
                sent.append((packet, addr))

            def close(self):
                pass

        fake = types.SimpleNamespace(
            socket=lambda *a: FakeSock(), AF_INET=2, SOCK_DGRAM=2,
            SOL_SOCKET=1, SO_BROADCAST=6)
        with mock.patch.object(ap2_pc, "socket", fake):
            ok, out = ap2_pc.execute("wake", "aa:bb:cc:dd:ee:ff")
        self.assertTrue(ok, out)
        self.assertEqual(len(sent), 2)  # 端口 9 和 7
        self.assertEqual(len(sent[0][0]), 102)  # 魔术包长度


class TestFileOps(unittest.TestCase):
    def setUp(self):
        self.dir = os.path.join(_TMP, "docs")
        os.makedirs(self.dir, exist_ok=True)
        with open(os.path.join(self.dir, "报告.txt"), "w",
                  encoding="utf-8") as f:
            f.write("hello ap2")

    def test_list_get_put(self):
        ok, out = ap2_pc.execute("list", self.dir)
        self.assertTrue(ok)
        self.assertIn("报告.txt", out)
        ok, out = ap2_pc.execute(
            "file-get", os.path.join(self.dir, "报告.txt"))
        self.assertTrue(ok)
        self.assertEqual(base64.b64decode(out).decode(), "hello ap2")
        big = os.path.join(self.dir, "big.bin")
        with open(big, "wb") as f:
            f.write(b"x" * 200_001)
        ok, out = ap2_pc.execute("file-get", big)
        self.assertFalse(ok)
        ok, out = ap2_pc.execute(
            "file-put", "收到.txt|" + base64.b64encode("你好".encode()).decode())
        self.assertTrue(ok, out)
        self.assertTrue(os.path.exists(
            os.path.join(_TMP, "AP2接收", "收到.txt")))

    def test_search_mkdir_rename_zip_unzip_delete(self):
        ok, out = ap2_pc.execute("file-search", "报告")
        self.assertTrue(ok)
        self.assertIn("报告.txt", out)
        ok, out = ap2_pc.execute("file-search", "/etc|passwd")
        self.assertFalse(ok)  # 只限用户目录
        new_dir = os.path.join(_TMP, "新建夹")
        ok, _ = ap2_pc.execute("mkdir", new_dir)
        self.assertTrue(ok)
        ok, _ = ap2_pc.execute("mkdir", "/tmp/ap2-outside-home")
        self.assertFalse(ok)
        renamed = os.path.join(self.dir, "报告2.txt")
        ok, _ = ap2_pc.execute(
            "rename", os.path.join(self.dir, "报告.txt") + "|" + renamed)
        self.assertTrue(ok)
        ok, out = ap2_pc.execute("zip", self.dir)
        self.assertTrue(ok, out)
        zpath = os.path.join(_TMP, "AP2接收", "docs.zip")
        self.assertTrue(os.path.exists(zpath))
        ok, out = ap2_pc.execute("unzip", zpath)
        self.assertTrue(ok, out)
        self.assertTrue(os.path.exists(
            os.path.join(_TMP, "AP2接收", "docs", "docs", "报告2.txt")))
        ok, _ = ap2_pc.execute("delete-file", renamed, confirmed=True)
        self.assertTrue(ok)
        self.assertFalse(os.path.exists(renamed))
        ok, _ = ap2_pc.execute("delete-file", "/etc/hostname",
                               confirmed=True)
        self.assertFalse(ok)  # 用户目录外拒绝
        ok, _ = ap2_pc.execute("delete-file", self.dir, confirmed=True)
        self.assertFalse(ok)  # 文件夹拒绝

    def test_unzip_zip_slip_rejected(self):
        evil_zip = os.path.join(_TMP, "evil.zip")
        with zipfile.ZipFile(evil_zip, "w") as z:
            z.writestr("../evil.txt", "x")
        ok, out = ap2_pc.execute("unzip", evil_zip)
        self.assertFalse(ok)
        self.assertFalse(os.path.exists(os.path.join(_TMP, "evil.txt")))

    def test_open_missing_and_shell_echo(self):
        ok, _ = ap2_pc.execute("open", "/no/such/path/ap2")
        self.assertFalse(ok)
        ok, out = ap2_pc.execute("shell", "echo 中文ok")
        self.assertTrue(ok, out)
        self.assertIn("中文ok", out)


class TestEcosystemKinds(unittest.TestCase):
    """生态补全新增 kind：真跑的真跑，平台不支持的必须明说。"""

    def setUp(self):
        self.dir = os.path.join(_TMP, "eco")
        os.makedirs(self.dir, exist_ok=True)
        self.file = os.path.join(self.dir, "hello.txt")
        with open(self.file, "w", encoding="utf-8") as f:
            f.write("hello")

    def test_sysinfo_and_capabilities(self):
        ok, out = ap2_pc.execute("sysinfo", "")
        self.assertTrue(ok, out)
        self.assertIn("CPU", out)
        self.assertIn("电脑端 v", out)
        ok, out = ap2_pc.execute("capabilities", "")
        data = json.loads(out)
        for kind in ("sysinfo", "file-hash", "dir-size", "recent-files",
                     "process-info", "copy-file"):
            self.assertIn(kind, data["capabilities"])
        for kind in ("service-control", "trash-file"):
            self.assertIn(kind, data["confirm_required"])

    def test_file_hash(self):
        ok, out = ap2_pc.execute("file-hash", self.file)
        self.assertTrue(ok, out)
        self.assertIn("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425"
                      "e73043362938b9824", out)  # sha256("hello")
        ok, out = ap2_pc.execute("file-hash", self.file + "|md5")
        self.assertTrue(ok)
        self.assertIn("5d41402abc4b2a76b9719d911017c592", out)
        for bad in (self.file + "|crc32", self.dir,
                    os.path.join(self.dir, "nope.txt"), ""):
            ok, _ = ap2_pc.execute("file-hash", bad)
            self.assertFalse(ok, bad)

    def test_dir_size_and_recent(self):
        sub = os.path.join(self.dir, "sub")
        os.makedirs(sub, exist_ok=True)
        with open(os.path.join(sub, "big.bin"), "wb") as f:
            f.write(b"x" * 3000)
        old = os.path.join(self.dir, "old.txt")
        with open(old, "w") as f:
            f.write("old")
        past = 1_000_000_000  # 2001 年，肯定不在最近 7 天
        os.utime(old, (past, past))
        ok, out = ap2_pc.execute("dir-size", self.dir)
        self.assertTrue(ok, out)
        self.assertIn("big.bin", out)
        ok, out = ap2_pc.execute("dir-size", self.file)
        self.assertTrue(ok)
        self.assertIn("5B", out)
        ok, _ = ap2_pc.execute("dir-size", "/no/such/dir")
        self.assertFalse(ok)
        ok, out = ap2_pc.execute("recent-files", self.dir + "|7")
        self.assertTrue(ok, out)
        self.assertIn("hello.txt", out)
        self.assertNotIn("old.txt", out)
        ok, _ = ap2_pc.execute("recent-files", "/etc|7")
        self.assertFalse(ok)  # 只限用户目录
        ok, _ = ap2_pc.execute("recent-files", self.dir + "|999")
        self.assertFalse(ok)

    def test_net_ping_validation_and_mock(self):
        for bad in ("", "-evil", "a b", "host|0", "host|99", "host;x"):
            ok, _ = ap2_pc.execute("net-ping", bad)
            self.assertFalse(ok, bad)
        with mock.patch.object(ap2_pc, "run_cmd",
                               return_value=(0, "64 bytes ttl=64")):
            ok, out = ap2_pc.execute("net-ping", "127.0.0.1|2")
            self.assertTrue(ok, out)
        with mock.patch.object(ap2_pc, "run_cmd",
                               return_value=(1, "100% packet loss")):
            ok, out = ap2_pc.execute("net-ping", "192.0.2.1|1")
            self.assertFalse(ok)
            self.assertIn("不通", out)
        with mock.patch.object(
                ap2_pc, "run_cmd",
                return_value=(2, "ping: socket: Operation not permitted")):
            ok, out = ap2_pc.execute("net-ping", "127.0.0.1|1")
            self.assertFalse(ok)
            self.assertIn("没权限", out)

    def test_processes_filter_and_info(self):
        ok, out = ap2_pc.execute("processes", "python")
        self.assertTrue(ok, out)
        self.assertIn("python", out.lower())
        ok, out = ap2_pc.execute("processes", "ap2-no-such-proc-xyz")
        self.assertTrue(ok)
        self.assertIn("没找到", out)
        ok, out = ap2_pc.execute("process-info", str(os.getpid()))
        self.assertTrue(ok, out)
        self.assertIn(str(os.getpid()), out)
        ok, out = ap2_pc.execute("process-info", "99999999")
        self.assertFalse(ok)
        ok, _ = ap2_pc.execute("process-info", "")
        self.assertFalse(ok)

    def test_services_and_control_gates(self):
        ok, out = ap2_pc.execute("services", "")
        self.assertTrue(out.strip())
        if not ok:  # 无 systemctl 的 Linux 必须明说
            self.assertIn("systemctl", out)
        for bad in ("", "start", "bogus|ssh", "start|bad;name"):
            ok, _ = ap2_pc.execute("service-control", bad, confirmed=True)
            self.assertFalse(ok, bad)
        ok, out = ap2_pc.execute("service-control", "stop|rpcss",
                                 confirmed=True)
        self.assertFalse(ok)
        self.assertIn("关键服务", out)
        ok, out = ap2_pc.execute("service-control", "restart|ssh")
        self.assertFalse(ok)
        self.assertIn("未在 AP2 确认", out)

    def test_clipboard_image_and_wifi_brightness(self):
        ok, out = ap2_pc.execute("clipboard-image",
                                 os.path.join(self.dir, "nope.png"))
        self.assertFalse(ok)
        ok, _ = ap2_pc.execute("clipboard-image", "/etc/hostname")
        self.assertFalse(ok)  # 用户目录外
        txt_as_img = os.path.join(self.dir, "x.txt")
        with open(txt_as_img, "w") as f:
            f.write("x")
        ok, _ = ap2_pc.execute("clipboard-image", txt_as_img)
        self.assertFalse(ok)  # 不是图片扩展名
        with mock.patch.object(ap2_pc.shutil, "which",
                               return_value=None), \
                mock.patch.object(ap2_pc, "IS_WIN", False), \
                mock.patch.object(ap2_pc, "IS_MAC", False):
            ok, out = ap2_pc.execute("clipboard-image", "")
            self.assertFalse(ok)
            self.assertIn("xclip", out)
            ok, out = ap2_pc.execute("wifi", "")
            self.assertFalse(ok)
            self.assertIn("nmcli", out)
        ok, _ = ap2_pc.execute("brightness", "150")
        self.assertFalse(ok)
        ok, out = ap2_pc.execute("brightness", "")
        self.assertTrue(out.strip())  # 有内屏给数值，没有明说不支持

    def test_copy_trash_reveal(self):
        dst = os.path.join(self.dir, "copy.txt")
        if os.path.exists(dst):
            os.remove(dst)
        ok, out = ap2_pc.execute("copy-file", self.file + "|" + dst)
        self.assertTrue(ok, out)
        ok, _ = ap2_pc.execute("copy-file", self.file + "|" + dst)
        self.assertFalse(ok)  # 不覆盖
        ok, _ = ap2_pc.execute("copy-file", self.dir + "|" + dst)
        self.assertFalse(ok)  # 文件夹拒绝
        ok, _ = ap2_pc.execute("copy-file", self.file + "|/tmp/x.txt")
        self.assertFalse(ok)  # 用户目录外
        ok, out = ap2_pc.execute("trash-file", dst)
        self.assertFalse(ok)
        self.assertIn("未在 AP2 确认", out)
        ok, out = ap2_pc.execute("trash-file", dst, confirmed=True)
        if ok:
            self.assertFalse(os.path.exists(dst))
        else:  # 无回收站工具的 Linux 明说，且文件还在
            self.assertTrue(os.path.exists(dst))
            self.assertIn("回收站", out)
        ok, _ = ap2_pc.execute("reveal", "/no/such/path")
        self.assertFalse(ok)
        import io as _io
        fake_proc = mock.Mock()
        fake_proc.stdout = _io.BytesIO(b"")
        fake_proc.stderr = _io.BytesIO(b"")
        fake_proc.stdin = _io.BytesIO()
        fake_proc.wait.return_value = 0
        fake_proc.poll.return_value = 0
        fake_proc.pid = 424242
        with mock.patch.object(ap2_pc.subprocess, "Popen",
                               return_value=fake_proc) as popen, \
                mock.patch.object(ap2_pc.shutil, "which",
                                  return_value="/usr/bin/xdg-open"):
            ok, out = ap2_pc.execute("reveal", self.file)
            if not ap2_pc.IS_WIN and not ap2_pc.IS_MAC:
                self.assertTrue(ok, out)
                popen.assert_called()

    def test_clipboard_text_and_unique_put(self):
        self.assertIn("只回传前 4000", ap2_pc._clip_text("x" * 5000))
        self.assertIn("空的", ap2_pc._clip_text(""))
        ok, _ = ap2_pc.execute("clipboard-set", "")
        self.assertFalse(ok)
        payload = "同名.txt|" + base64.b64encode(b"1").decode()
        ok, first = ap2_pc.execute("file-put", payload)
        self.assertTrue(ok, first)
        ok, second = ap2_pc.execute("file-put", payload)
        self.assertTrue(ok, second)
        self.assertNotEqual(first, second)  # 同名不覆盖，自动改名
        self.assertTrue(os.path.exists(first.replace("电脑已收到 ", "")))
        self.assertTrue(os.path.exists(second.replace("电脑已收到 ", "")))

    def test_shell_new_dangerous_words(self):
        for cmd in ("net stop spooler", "systemctl stop ssh",
                    "sc delete foo", "vssadmin delete shadows"):
            ok, out = ap2_pc.execute("shell", cmd)
            self.assertFalse(ok, cmd)
            self.assertIn("确认", out)


class TestWindowsBranches(unittest.TestCase):
    """Windows 真机没法在这里验，用 mock 验分支逻辑和解析。"""

    def win(self):
        return mock.patch.multiple(ap2_pc, IS_WIN=True, IS_MAC=False)

    def test_win_sysinfo_processes_services(self):
        with self.win(), mock.patch.object(
                ap2_pc, "run_ps", return_value=(0, json.dumps({
                    "cpu": "Intel Test", "cores": 8, "threads": 16,
                    "mem_total": 16_000_000_000, "mem_free_kb": 8_000_000,
                    "load": 12, "os": "Windows 11"}))):
            ok, out = ap2_pc.execute("sysinfo", "")
            self.assertTrue(ok, out)
            self.assertIn("Intel Test", out)
            self.assertIn("CPU 当前占用 12%", out)
        csv_out = ('"chrome.exe","1234","Console","1","500,000 K"\n'
                   '"notepad.exe","55","Console","1","10,000 K"\n')
        with self.win(), mock.patch.object(ap2_pc, "run_cmd",
                                           return_value=(0, csv_out)):
            ok, out = ap2_pc.execute("processes", "")
            self.assertTrue(ok, out)
            self.assertLess(out.index("chrome"), out.index("notepad"))
            ok, out = ap2_pc.execute("processes", "notepad")
            self.assertIn("notepad", out)
            self.assertNotIn("chrome", out)
        svc = json.dumps([
            {"Name": "Spooler", "DisplayName": "Print Spooler",
             "Status": "Running", "StartType": "Automatic"},
            {"Name": "Fax", "DisplayName": "Fax",
             "Status": "Stopped", "StartType": "Manual"}])
        with self.win(), mock.patch.object(ap2_pc, "run_ps",
                                           return_value=(0, svc)):
            ok, out = ap2_pc.execute("services", "")
            self.assertTrue(ok, out)
            self.assertIn("Spooler", out)
            self.assertNotIn("Fax", out)  # 默认只列运行中
            ok, out = ap2_pc.execute("services", "fax")
            self.assertIn("Fax", out)

    def test_win_service_control_wifi_brightness(self):
        with self.win(), mock.patch.object(ap2_pc, "run_ps",
                                           return_value=(0, "OK")):
            ok, out = ap2_pc.execute("service-control", "restart|Spooler",
                                     confirmed=True)
            self.assertTrue(ok, out)
        with self.win(), mock.patch.object(
                ap2_pc, "run_ps",
                return_value=(0, "ERR:拒绝访问")):
            ok, out = ap2_pc.execute("service-control", "stop|Spooler",
                                     confirmed=True)
            self.assertFalse(ok)
            self.assertIn("管理员权限", out)
        netsh = ("    State                  : connected\n"
                 "    SSID                   : HomeWiFi\n"
                 "    BSSID                  : aa:bb:cc:dd:ee:ff\n"
                 "    Signal                 : 86%\n"
                 "    Channel                : 36\n")
        with self.win(), mock.patch.object(ap2_pc, "run_cmd",
                                           return_value=(0, netsh)):
            ok, out = ap2_pc.execute("wifi", "")
            self.assertTrue(ok, out)
            self.assertIn("HomeWiFi", out)
            self.assertIn("86%", out)
        with self.win(), mock.patch.object(
                ap2_pc, "run_cmd",
                return_value=(0, "There is no wireless interface")):
            ok, out = ap2_pc.execute("wifi", "")
            self.assertFalse(ok)
            self.assertIn("无线网卡", out)
        with self.win(), mock.patch.object(ap2_pc, "run_ps",
                                           return_value=(0, "70")):
            ok, out = ap2_pc.execute("brightness", "")
            self.assertTrue(ok, out)
            self.assertIn("70%", out)
        with self.win(), mock.patch.object(ap2_pc, "run_ps",
                                           return_value=(0, "NONE")):
            ok, out = ap2_pc.execute("brightness", "")
            self.assertFalse(ok)
            self.assertIn("台式机", out)
            ok, out = ap2_pc.execute("clipboard-image", "")
            self.assertFalse(ok)
            self.assertIn("没有图片", out)

    def test_win_ping_unreachable_and_reveal(self):
        # Windows ping 无法访问也返回 0，不能假装通
        with self.win(), mock.patch.object(
                ap2_pc, "run_cmd",
                return_value=(0, "Reply from 192.168.1.2: "
                                 "Destination host unreachable.")):
            ok, out = ap2_pc.execute("net-ping", "192.168.1.99|1")
            self.assertFalse(ok)
            self.assertIn("不通", out)
        with self.win(), mock.patch.object(ap2_pc.subprocess,
                                           "Popen") as popen:
            ok, out = ap2_pc.execute("reveal", _TMP)
            self.assertTrue(ok, out)
            args = popen.call_args[0][0]
            self.assertEqual(args[0], "explorer.exe")
            self.assertTrue(args[1].startswith("/select,"))


class TestConfigRecovery(unittest.TestCase):
    def test_corrupt_config_backed_up_not_crash(self):
        cfg_path = os.path.join(_TMP, "cfg.json")
        with open(cfg_path, "w") as f:
            f.write("{这不是json")
        answers = iter(["1",
                        json.dumps({"repo": "u/r", "secret": "s3cret"}),
                        "tok", ""])
        with mock.patch.object(ap2_pc, "CONFIG", cfg_path), \
                mock.patch.object(ap2_pc.getpass, "getpass",
                                  lambda *a: next(answers)), \
                mock.patch("builtins.input", lambda *a: next(answers)):
            cfg = ap2_pc.load_config()
        self.assertEqual(cfg["secret"], "s3cret")
        backups = [n for n in os.listdir(_TMP) if n.startswith("cfg.json.bad-")]
        self.assertEqual(len(backups), 1)

    def test_missing_token_filled_keep_secret(self):
        cfg_path = os.path.join(_TMP, "cfg2.json")
        with open(cfg_path, "w", encoding="utf-8") as f:
            json.dump({"repo": "u/r", "secret": "keepme"}, f)
        with mock.patch.object(ap2_pc, "CONFIG", cfg_path), \
                mock.patch.object(ap2_pc.getpass, "getpass",
                                  lambda *a: "newtok"), \
                mock.patch("builtins.input", lambda *a: "newtok"):
            cfg = ap2_pc.load_config()
        self.assertEqual(cfg["secret"], "keepme")
        self.assertEqual(cfg["token"], "newtok")



class TestAuditFix(unittest.TestCase):
    """审计高优先修复：下载私网拦截、输出限长、LAN 去重、队列损坏。"""

    def test_private_hosts_blocked(self):
        for host in ("localhost", "127.0.0.1", "10.0.0.5",
                     "192.168.1.1", "172.16.0.1", "::1",
                     "169.254.1.1", "printer.local", "nas.lan"):
            self.assertTrue(ap2_pc._host_is_private(host), host)

    def test_download_url_validation(self):
        for bad in ("ftp://example.com/a", "https://user:pw@example.com/a",
                    "http://127.0.0.1/a", "http://10.1.2.3/a",
                    "https://[::1]/a", "example.com/a"):
            with self.assertRaises(ValueError, msg=bad):
                ap2_pc._validate_download_url(bad)
        ok, msg = ap2_pc.execute("download", "http://127.0.0.1:9/x.bin")
        self.assertFalse(ok)

    def test_run_cmd_output_capped_and_drained(self):
        import sys as _sys
        code = "import sys; sys.stdout.write('a' * 3000000)"
        rc, out = ap2_pc.run_cmd([_sys.executable, "-c", code], timeout=30)
        self.assertEqual(rc, 0)
        self.assertLess(len(out), 2_200_000)
        self.assertIn("截断", out)

    def test_run_cmd_timeout_kills(self):
        import subprocess as _sp
        import sys as _sys
        with self.assertRaises(_sp.TimeoutExpired):
            ap2_pc.run_cmd(
                [_sys.executable, "-c", "import time; time.sleep(30)"],
                timeout=1)

    def test_lan_dedup_claim_replay_conflict(self):
        rid = "test-req-audit-0001"
        state, _ = ap2_pc._lan_dedup_claim(rid, "digest-a")
        self.assertEqual(state, "claimed")
        state, _ = ap2_pc._lan_dedup_claim(rid, "digest-a")
        self.assertEqual(state, "in_progress")
        state, _ = ap2_pc._lan_dedup_claim(rid, "digest-b")
        self.assertEqual(state, "conflict")
        ap2_pc._lan_dedup_complete(rid, "digest-a", True, "结果")
        state, entry = ap2_pc._lan_dedup_claim(rid, "digest-a")
        self.assertEqual(state, "replay")
        self.assertTrue(entry[2])
        self.assertEqual(entry[3], "结果")
        # 非法 requestId 不参与去重
        state, _ = ap2_pc._lan_dedup_claim("短", "digest-a")
        self.assertEqual(state, "claimed")

    def test_fetch_queue_corrupt_not_overwritten(self):
        body = json.dumps({"content": base64.b64encode(
            b"cipher").decode(), "sha": "abc"})
        with mock.patch.object(ap2_pc, "CFG",
                               {"repo": "u/r", "token": "t"}), \
                mock.patch.object(ap2_pc, "http",
                               return_value=(200, body)), \
                mock.patch.object(ap2_pc, "decrypt",
                                  return_value='{"不是": "数组"}'):
            with self.assertRaises(RuntimeError):
                ap2_pc.fetch_queue()

    def test_shell_too_long_rejected(self):
        ok, msg = ap2_pc.execute("shell", "echo " + "x" * 20001)
        self.assertFalse(ok)
        self.assertIn("太长", msg)

    def test_file_put_oversize_base64_precheck(self):
        big = "A" * (ap2_pc.FILE_PUT_MAX * 2)
        ok, msg = ap2_pc.execute("file-put", "x.txt|" + big)
        self.assertFalse(ok)



class TestV13(unittest.TestCase):
    def test_ui_and_browser(self):
        import ap2_pc as m
        ok, r = m.execute("ui-tree", "")
        if not m.IS_WIN:
            self.assertFalse(ok); self.assertIn("Windows", r)
        ok, r = m.execute("ui-click", "确定")
        self.assertFalse(ok); self.assertIn("确认", r)
        ok, r = m.execute("ui-set-text", "无竖线", confirmed=True)
        self.assertFalse(ok)
        self.assertFalse(m.execute("browser-open", "")[0])
        self.assertFalse(m.execute("browser-search", "")[0])
        self.assertFalse(m.execute("browser-fetch", "http://127.0.0.1:9/x")[0])
        caps = m.capabilities()
        for c in ("browser-open", "browser-search", "browser-fetch"):
            self.assertIn(c, caps)
        self.assertIn("ui-click", m.CONFIRM_REQUIRED)
        self.assertIn("ui-set-text", m.CONFIRM_REQUIRED)


class TestWake(unittest.TestCase):
    def test_parse(self):
        import ap2_pc as m
        self.assertIsNone(m.parse_voice_command("打开记事本"))
        self.assertEqual(m.parse_voice_command("小欧小欧 截屏"), ("screenshot", ""))
        self.assertEqual(m.parse_voice_command("小欧小欧，锁屏"), ("lock", ""))
        self.assertEqual(m.parse_voice_command("小欧同学 搜天气"), ("browser-search", "天气"))
        self.assertEqual(m.parse_voice_command("小欧小欧 打开记事本"), ("open", "记事本"))
        ok, r = m.execute("voice-command", "随便说")
        self.assertFalse(ok)
        ok, r = m.execute("voice-command", "小欧小欧 锁屏")
        self.assertFalse(ok); self.assertIn("确认", r)
        ok, r = m.execute("voice-wake-status", "")
        self.assertTrue(ok); self.assertIn("唤醒", r)
        self.assertIn("voice-command", m.capabilities())


class TestAdapt(unittest.TestCase):
    def test_memory_plugin_model(self):
        import ap2_pc as m
        ok, r = m.execute("memory-put", "qualifier|回答简短")
        self.assertTrue(ok, r)
        ok, r = m.execute("memory-get", "")
        self.assertTrue(ok); self.assertIn("回答简短", r)
        self.assertFalse(m.execute("memory-put", "bad")[0])
        ok, r = m.execute("plugin-list", "")
        self.assertTrue(ok)
        ok, r = m.execute("plugin-run", "不存在")
        self.assertFalse(ok)
        ok, r = m.execute("model-config-export", "")
        self.assertTrue(ok)
        self.assertFalse(m.execute("model-config-import", "notjson")[0])
        ok, r = m.execute("model-config-import", '{"model":"glm"}')
        self.assertTrue(ok)
        for c in ("memory-put", "plugin-list", "screenshot-translate"):
            self.assertIn(c, m.capabilities())


class TestVoiceCall(unittest.TestCase):
    def test_call(self):
        import ap2_pc as m
        ok, r = m.execute("voice-call-start", "")
        self.assertTrue(ok); self.assertIn("常听", r)
        ok, r = m.execute("voice-call-status", "")
        self.assertTrue(ok); self.assertIn("进行中", r)
        self.assertFalse(m.execute("voice-speak", "")[0])
        ok, r = m.execute("voice-call-stop", "")
        self.assertTrue(ok)
        self.assertIn("voice-call-start", m.capabilities())

class TestProtocolAlign(unittest.TestCase):
    """手机电脑相互适配：两端协议一致性盯防。"""

    def test_help_covers_all_capabilities(self):
        # capabilities 声明的每个 kind，help 里都要有说明
        for kind in ap2_pc.capabilities():
            self.assertIn(kind, ap2_pc.HELP_TEXT, kind)

    def test_phone_has_entry_for_every_kind(self):
        # 手机端源码里每个电脑 kind 都要有入口字符串
        import glob
        phone = ""
        root = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                            "..", "app", "src", "main", "java")
        for f in glob.glob(root + "/**/*.kt", recursive=True):
            with open(f, encoding="utf-8", errors="ignore") as fh:
                phone += fh.read()
        if not phone:
            self.skipTest("手机源码不在旁边（打包环境）")
        import re as _re
        with open(os.path.join(os.path.dirname(
                os.path.abspath(__file__)), "ap2_pc.py"),
                encoding="utf-8") as fh:
            src = fh.read()
        inner = src[src.index("def _execute_inner"):]
        kinds = set(_re.findall(r'kind == "([a-z-]+)"', inner))
        for t in _re.findall(r'kind in \(([^)]*)\)', inner):
            kinds |= set(_re.findall(r'"([a-z-]+)"', t))
        self.assertGreaterEqual(len(kinds), 70)
        for kind in sorted(kinds):
            self.assertIn('"%s"' % kind, phone, kind)

    def test_confirm_kinds_match_phone(self):
        # 确认表唯一真源 protocol.json：电脑 CONFIRM_REQUIRED 与
        # 手机生成文件 PcProtocol.CONFIRM_KINDS 都必须与它一致
        # （完整契约校验见 tools/check_pc_protocol.py / test_protocol）
        import json as _json
        import re as _re
        here = os.path.dirname(os.path.abspath(__file__))
        with open(os.path.join(here, "protocol.json"),
                  encoding="utf-8") as fh:
            proto = _json.load(fh)
        confirm = {k["kind"] for k in proto["kinds"]
                   if k["confirm"] == "always"}
        self.assertEqual(set(ap2_pc.CONFIRM_REQUIRED), confirm)
        f = os.path.join(here, "..", "app", "src", "main", "java",
                         "com", "xlm", "aperiolite", "core",
                         "PcProtocol.kt")
        if not os.path.exists(f):
            self.skipTest("手机源码不在旁边")
        with open(f, encoding="utf-8") as fh:
            src = fh.read()
        m = _re.search(r"CONFIRM_KINDS: Set<String> = setOf\(([^)]*)\)",
                       src)
        self.assertIsNotNone(m)
        phone = set(_re.findall(r'"([a-z-]+)"', m.group(1)))
        self.assertEqual(phone, confirm)

    def test_voice_speak_passes_text_env(self):
        # Windows 朗读文本必须经环境变量真传过去（以前没传，念空）
        seen = {}
        def fake_run_ps(script, timeout=20, input_text=None,
                        sta=False, env_extra=None):
            seen.update(env_extra or {})
            return 0, ""
        with mock.patch.object(ap2_pc, "IS_WIN", True), \
                mock.patch.object(ap2_pc, "run_ps", fake_run_ps):
            ok, _ = ap2_pc.execute("voice-speak", "你好世界")
        self.assertTrue(ok)
        self.assertEqual(seen.get("AP2_TTS_TEXT"), "你好世界")

    def test_unknown_kind_wording(self):
        ok, out = ap2_pc.execute("no-such-kind", "")
        self.assertFalse(ok)
        self.assertIn("不认识的命令类型", out)
        self.assertIn("help", out)


class TestCoverageAndSpeed(unittest.TestCase):
    """73 种能力里此前测试没提到的 4 种 + 速度/稳定优化回归。"""

    def test_memory_list_and_ui_read(self):
        ok, _ = ap2_pc.execute("memory-put", "memory|复跑标记")
        self.assertTrue(ok)
        ok, out = ap2_pc.execute("memory-list", "")
        self.assertTrue(ok)
        self.assertIn("复跑标记", out)
        ok, out = ap2_pc.execute("ui-read", "")
        if not ap2_pc.IS_WIN:
            self.assertFalse(ok)
            self.assertIn("Windows", out)

    def test_clipboard_get_and_shutdown_cancel_mocked(self):
        # 剪贴板：mock 掉系统命令，不碰真剪贴板
        with mock.patch.object(ap2_pc, "IS_WIN", True), \
                mock.patch.object(ap2_pc, "run_ps",
                                  return_value=(0, "剪贴板文字")):
            ok, out = ap2_pc.execute("clipboard-get", "")
        self.assertTrue(ok)
        self.assertIn("剪贴板文字", out)
        # shutdown-cancel：mock run_cmd，绝不真发关机取消到本机以外
        with mock.patch.object(ap2_pc, "IS_WIN", True), \
                mock.patch.object(ap2_pc, "run_cmd",
                                  return_value=(0, "")) as rc:
            ok, out = ap2_pc.execute("shutdown-cancel", "")
        self.assertTrue(ok)
        self.assertEqual(rc.call_args[0][0], ["shutdown", "/a"])

    def test_fetch_queue_etag_304_reuses_cache(self):
        payload = json.dumps({"content": base64.b64encode(
            b"cipher").decode(), "sha": "sha1"})
        calls = []

        def fake_http(method, url, body=None, headers=None,
                      return_headers=False):
            calls.append(dict(headers or {}))
            if len(calls) == 1:
                return 200, payload, {"ETag": '"v1"'}
            return 304, "", {"ETag": '"v1"'}

        ap2_pc._queue_cache.update(etag=None, queue=None, sha=None)
        try:
            with mock.patch.object(ap2_pc, "CFG",
                                   {"repo": "u/r", "token": "t"}), \
                    mock.patch.object(ap2_pc, "http", fake_http), \
                    mock.patch.object(
                        ap2_pc, "decrypt",
                        return_value='[{"id": "1", "status": "待电脑处理"}]'):
                q1, sha1 = ap2_pc.fetch_queue()
                q1[0]["status"] = "已执行"  # 主循环改动不能污染缓存
                q2, sha2 = ap2_pc.fetch_queue()
            self.assertEqual((sha1, sha2), ("sha1", "sha1"))
            self.assertEqual(calls[1].get("If-None-Match"), '"v1"')
            self.assertEqual(q2[0]["status"], "待电脑处理")
        finally:
            ap2_pc._queue_cache.update(etag=None, queue=None, sha=None)

    def test_capabilities_cached_and_copied(self):
        caps = ap2_pc.capabilities()
        caps.append("bogus-kind")
        self.assertNotIn("bogus-kind", ap2_pc.capabilities())

    def test_run_cmd_closes_pipes(self):
        import warnings
        with warnings.catch_warnings():
            warnings.simplefilter("error", ResourceWarning)
            rc, out = ap2_pc.run_cmd(
                [sys.executable, "-c", "print('ok')"])
            self.assertEqual(rc, 0)
            self.assertIn("ok", out)
            import gc
            gc.collect()  # 漏关管道会在这里抛 ResourceWarning


class TestV15Batch(unittest.TestCase):
    def test_batch_ok_and_partial(self):
        import json as _j
        ok, out = ap2_pc.execute("batch", _j.dumps(
            [{"kind": "ping"}, {"kind": "uptime"}]))
        self.assertTrue(ok); self.assertIn("成功 2 件", out)
        ok, out = ap2_pc.execute("batch", _j.dumps(
            [{"kind": "ping"}, {"kind": "shutdown"}]))
        self.assertFalse(ok); self.assertIn("成功 1 件", out)
    def test_batch_limits(self):
        import json as _j
        self.assertFalse(ap2_pc.execute("batch", "[]")[0])
        self.assertFalse(ap2_pc.execute("batch", "not json")[0])
        # 9 件不再被旧 8 件顶拦（防失控顶 200）
        ok, out = ap2_pc.execute("batch", _j.dumps(
            [{"kind": "ping"}] * 9))
        self.assertTrue(ok); self.assertIn("成功 9 件", out)
        self.assertFalse(ap2_pc.execute("batch", _j.dumps(
            [{"kind": "ping"}] * 201))[0])
        ok, out = ap2_pc.execute("batch", _j.dumps(
            [{"kind": "batch", "text": "[]"}]))
        self.assertFalse(ok)
    def test_capabilities_protocol_fields(self):
        import json as _j
        ok, out = ap2_pc.execute("capabilities", "")
        d = _j.loads(out)
        self.assertEqual(d["version"], "1.6")
        self.assertEqual(d["protocol"], 2)
        self.assertIn("batch", d["capabilities"])
        self.assertEqual(d["batch_max"], 200)


if __name__ == "__main__":
    unittest.main(verbosity=2)

