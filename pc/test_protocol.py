#!/usr/bin/env python3
# 跨端协议自测：protocol.json 唯一真源、两端一致、拆分模块。
# 完整契约校验在 tools/check_pc_protocol.py（CI 门禁），
# 这里跑它 + 协议加载失败模式 + 三平台能力条件。
# 跑法：python3 test_protocol.py
import importlib.util
import json
import os
import sys
import tempfile
import unittest

_TMP = tempfile.mkdtemp(prefix="ap2-protocol-test-")
os.environ["HOME"] = _TMP
os.environ["USERPROFILE"] = _TMP
os.environ["AP2_PC_LOG"] = os.path.join(_TMP, "ap2_pc.log")
os.environ["AP2_PC_DATA_DIR"] = _TMP
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import ap2_pc  # noqa: E402
import ap2_protocol  # noqa: E402


def setUpModule():
    os.environ["HOME"] = _TMP
    os.environ["USERPROFILE"] = _TMP
    os.environ["AP2_PC_LOG"] = os.path.join(_TMP, "ap2_pc.log")
    os.environ["AP2_PC_DATA_DIR"] = _TMP


class TestProtocolSource(unittest.TestCase):
    def test_protocol_json_is_single_source(self):
        with open(os.path.join(HERE, "protocol.json"),
                  encoding="utf-8") as f:
            proto = json.load(f)
        names = [k["kind"] for k in proto["kinds"]]
        self.assertEqual(len(names), len(set(names)))
        self.assertEqual(set(ap2_protocol.KIND_NAMES), set(names))
        confirm = {k["kind"] for k in proto["kinds"]
                   if k["confirm"] == "always"}
        self.assertEqual(set(ap2_pc.CONFIRM_REQUIRED), confirm)
        self.assertEqual(ap2_pc.DANGEROUS,
                         proto["dangerous_shell_words"])
        for name in names:
            self.assertIn(name, ap2_pc.HELP_TEXT, name)

    def test_capabilities_by_platform(self):
        allk = set(ap2_protocol.KIND_NAMES)
        win = ap2_protocol.capabilities_for(
            "windows", lambda t: "/usr/bin/" + t, lambda m: True,
            lambda: True)
        self.assertEqual(set(win), allk)  # Windows 全工具 75 种
        mac = ap2_protocol.capabilities_for(
            "macos", lambda t: "/usr/bin/" + t, lambda m: True,
            lambda: True)
        for absent in ("ui-click", "mouse", "media", "brightness",
                       "service-control"):
            self.assertNotIn(absent, mac, absent)
        bare = ap2_protocol.capabilities_for(
            "linux", lambda t: None, lambda m: False, lambda: False)
        for absent in ("ui-tree", "clash", "screenshot", "type-text",
                       "clipboard-get", "window-list"):
            self.assertNotIn(absent, bare, absent)
        self.assertIn("ping", bare)

    def test_missing_protocol_fails_loud(self):
        # protocol.json 缺失/损坏必须明说整包更新，不拿旧表凑合
        old = os.environ.get("AP2_PROTOCOL_JSON")
        os.environ["AP2_PROTOCOL_JSON"] = os.path.join(
            _TMP, "no-such-protocol.json")
        try:
            with self.assertRaises(RuntimeError) as cm:
                ap2_protocol._load()
            self.assertIn("protocol.json", str(cm.exception))
        finally:
            if old is None:
                os.environ.pop("AP2_PROTOCOL_JSON", None)
            else:
                os.environ["AP2_PROTOCOL_JSON"] = old

    def test_split_modules_reexported(self):
        # 拆分后旧入口不变：execute/LanHandler/parse_voice_command
        for name in ("execute", "capabilities", "LanHandler",
                     "LanServer", "parse_voice_command",
                     "acquire_single_instance", "udp_server"):
            self.assertTrue(hasattr(ap2_pc, name), name)
        with open(os.path.join(HERE, "ap2_pc.py"),
                  encoding="utf-8") as f:
            self.assertLessEqual(len(f.read().splitlines()), 1600)

    def test_contract_checker_passes(self):
        # CI 门禁同一脚本：两端 kind/参数/确认一致
        path = os.path.join(HERE, "..", "tools",
                            "check_pc_protocol.py")
        if not os.path.exists(path):
            self.skipTest("校验脚本不在旁边（打包环境）")
        spec = importlib.util.spec_from_file_location(
            "check_pc_protocol", path)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        self.assertEqual(mod.main(), 0)


if __name__ == "__main__":
    unittest.main()
