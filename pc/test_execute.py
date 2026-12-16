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
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import ap2_pc  # noqa: E402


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
                 ("lock", ""), ("sleep", "")]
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


class TestConfigRecovery(unittest.TestCase):
    def test_corrupt_config_backed_up_not_crash(self):
        cfg_path = os.path.join(_TMP, "cfg.json")
        with open(cfg_path, "w") as f:
            f.write("{这不是json")
        answers = iter(["1",
                        json.dumps({"repo": "u/r", "secret": "s3cret"}),
                        "tok", ""])
        with mock.patch.object(ap2_pc, "CONFIG", cfg_path), \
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
                mock.patch("builtins.input", lambda *a: "newtok"):
            cfg = ap2_pc.load_config()
        self.assertEqual(cfg["secret"], "keepme")
        self.assertEqual(cfg["token"], "newtok")


if __name__ == "__main__":
    unittest.main(verbosity=2)
