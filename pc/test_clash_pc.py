#!/usr/bin/env python3
# 电脑内置 Clash 精简版单测：不联网、不真改系统代理、不真下载大文件。
import hashlib
import io
import json
import os
import tempfile
import unittest
import zipfile
from unittest import mock

import ap2_pc
import clash_pc

SUB = """mixed-port: 7890
proxies:
  - name: 新加坡节点
    type: ss
    server: example.com
    port: 443
    cipher: aes-128-gcm
    password: test
  - {name: 日本节点, type: ss, server: example.com, port: 443,
     cipher: aes-128-gcm, password: test}
proxy-groups:
  - name: 自动
    type: url-test
    proxies: [新加坡节点, 日本节点]
rules:
  - MATCH,自动
"""


class FakeProxyStore:
    def __init__(self, initial):
        self.values = dict(initial)

    def read(self):
        return dict(self.values)

    def write(self, values):
        for k, v in values.items():
            self.values[k] = v


class ClashTestBase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.store = FakeProxyStore({
            "ProxyEnable": 0, "ProxyServer": "old:1234",
            "ProxyOverride": "localhost", "AutoConfigURL": None})
        self.mgr = clash_pc.ClashManager(
            data_dir=self.tmp.name,
            bundled_zip=os.path.join(self.tmp.name, "no-bundle.zip"),
            proxy_store=self.store)


class TestSubscription(ClashTestBase):
    def test_validate(self):
        ok, count = clash_pc.validate_subscription_text(SUB)
        self.assertTrue(ok)
        self.assertEqual(count, 2)
        for bad in ("", "<html>login</html>", "foo: bar"):
            self.assertFalse(
                clash_pc.validate_subscription_text(bad)[0], bad)

    def test_mask_url_hides_secret(self):
        masked = clash_pc.mask_url(
            "https://airport.example.com/sub?token=SECRET123")
        self.assertIn("airport.example.com", masked)
        self.assertNotIn("SECRET123", masked)
        self.assertNotIn("token", masked)

    def test_set_url_and_status_no_secret_echo(self):
        ok, msg = self.mgr.set_subscription_url(
            "https://airport.example.com/sub?token=SECRET123")
        self.assertTrue(ok)
        self.assertNotIn("SECRET123", msg)
        ok, status = self.mgr.status()
        self.assertTrue(ok)
        self.assertNotIn("SECRET123", status)
        # 只存本机配置文件
        with open(self.mgr.cfg_path, encoding="utf-8") as f:
            self.assertIn("SECRET123", f.read())

    def test_bad_url_rejected(self):
        for bad in ("", "airport.example.com", "ftp://x/y"):
            self.assertFalse(self.mgr.set_subscription_url(bad)[0], bad)

    def test_import_local_file_and_bad_keeps_old(self):
        path = os.path.join(self.tmp.name, "sub.yaml")
        with open(path, "w", encoding="utf-8") as f:
            f.write(SUB)
        ok, msg = self.mgr.import_subscription_file(path)
        self.assertTrue(ok, msg)
        self.assertIn("2 个节点", msg)
        bad = os.path.join(self.tmp.name, "bad.yaml")
        with open(bad, "w", encoding="utf-8") as f:
            f.write("<html>no</html>")
        ok, _ = self.mgr.import_subscription_file(bad)
        self.assertFalse(ok)
        with open(self.mgr.sub_path, encoding="utf-8") as f:
            self.assertEqual(f.read(), SUB)  # 旧订阅保留

    def test_update_without_url_clear(self):
        ok, msg = self.mgr.update_subscription()
        self.assertFalse(ok)
        self.assertIn("还没填订阅链接", msg)


class TestConfigAndAsset(ClashTestBase):
    def test_build_config(self):
        text = clash_pc.build_config_text(7890, 19090, "s3cret")
        self.assertIn("mixed-port: 7890", text)
        self.assertIn("type: file", text)
        self.assertIn("path: ./subscription.yaml", text)
        self.assertIn("MATCH,AP上网", text)
        self.assertNotIn("GEOIP", text)  # 离线不下 geo 数据
        self.assertNotIn("GEOSITE", text)

    def test_pick_asset_prefers_compatible(self):
        assets = [
            {"name": "mihomo-windows-amd64-v3-v1.19.35.zip"},
            {"name": "mihomo-windows-amd64-compatible-v1.19.35.zip"},
            {"name": "mihomo-windows-amd64-v1.19.35.zip"},
            {"name": "mihomo-linux-amd64-compatible-v1.19.35.gz"},
        ]
        picked = clash_pc.pick_core_asset(
            assets, system="windows", machine="AMD64")
        self.assertEqual(
            picked["name"],
            "mihomo-windows-amd64-compatible-v1.19.35.zip")
        self.assertIsNone(clash_pc.pick_core_asset(
            assets, system="windows", machine="mips"))


class TestBundledCore(ClashTestBase):
    def _make_bundle(self, payload=b"MZ" + b"x" * 2_000_000):
        bundle = os.path.join(self.tmp.name, "bundle.zip")
        with zipfile.ZipFile(bundle, "w") as z:
            z.writestr("mihomo-windows-amd64-compatible.exe", payload)
        return bundle

    def test_extract_offline(self):
        mgr = clash_pc.ClashManager(
            data_dir=self.tmp.name, bundled_zip=self._make_bundle(),
            proxy_store=self.store)
        with mock.patch.object(clash_pc, "IS_WIN", True):
            ok, msg = mgr.ensure_core()
        self.assertTrue(ok, msg)
        self.assertIn("离线解包", msg)
        self.assertGreater(os.path.getsize(mgr.core_path), 1_000_000)
        # 第二次直接就绪，不重复解包
        ok, msg = mgr.ensure_core()
        self.assertTrue(ok)
        self.assertIn("已就绪", msg)


class TestSystemProxy(ClashTestBase):
    def test_on_requires_running(self):
        ok, msg = self.mgr.set_system_proxy(True)
        self.assertFalse(ok)
        self.assertIn("还没启动", msg)
        self.assertEqual(self.store.values["ProxyEnable"], 0)

    def test_on_off_restores_original(self):
        with mock.patch.object(self.mgr, "is_running",
                               return_value=True), \
                mock.patch.object(self.mgr, "_port_open",
                                  return_value=True):
            ok, _ = self.mgr.set_system_proxy(True)
        self.assertTrue(ok)
        self.assertEqual(self.store.values["ProxyEnable"], 1)
        self.assertEqual(self.store.values["ProxyServer"],
                         "127.0.0.1:7890")
        ok, msg = self.mgr.set_system_proxy(False)
        self.assertTrue(ok, msg)
        self.assertEqual(self.store.values["ProxyEnable"], 0)
        self.assertEqual(self.store.values["ProxyServer"], "old:1234")
        self.assertEqual(self.store.values["ProxyOverride"],
                         "localhost")

    def test_off_without_backup_refuses(self):
        ok, msg = self.mgr.set_system_proxy(False)
        self.assertFalse(ok)
        self.assertIn("没存过", msg)


class TestHandleAndRemote(ClashTestBase):
    def test_handle_actions(self):
        ok, out = self.mgr.handle("status")
        self.assertTrue(ok)
        self.assertIn("核心", out)
        ok, out = self.mgr.handle("不存在的操作xyz")
        self.assertFalse(ok)
        ok, out = self.mgr.handle("help")
        self.assertTrue(ok)
        self.assertIn("setup", out)

    def test_remote_rejects_subscription_url(self):
        ok, out = ap2_pc.execute(
            "clash", "https://airport.example.com/sub?token=SECRET")
        self.assertFalse(ok)
        self.assertIn("只在电脑上填", out)
        self.assertNotIn("SECRET", out)

    def test_capability_and_help(self):
        self.assertIn("clash", ap2_pc.capabilities())
        self.assertIn("clash", ap2_pc.HELP_TEXT)


class TestDownloadCoreMock(ClashTestBase):
    def test_digest_mismatch_rejected(self):
        payload = b"MZ" + b"x" * 2_000_000
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr("mihomo-windows-amd64-compatible.exe", payload)
        blob = buf.getvalue()
        release = {"tag_name": "v9.9.9", "assets": [{
            "name": "mihomo-windows-amd64-compatible-v9.9.9.zip",
            "browser_download_url":
                "https://github.com/MetaCubeX/mihomo/releases/"
                "download/v9.9.9/x.zip",
            "digest": "sha256:" + "0" * 64}]}

        class Resp(io.BytesIO):
            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

        calls = []

        def fake_open(req, timeout=30):
            calls.append(req.full_url)
            if "api.github.com" in req.full_url:
                return Resp(json.dumps(release).encode())
            return Resp(blob)

        mgr = clash_pc.ClashManager(
            data_dir=self.tmp.name,
            bundled_zip=os.path.join(self.tmp.name, "none.zip"),
            proxy_store=self.store, opener=fake_open)
        with mock.patch.object(clash_pc.platform, "system",
                               return_value="Windows"), \
                mock.patch.object(clash_pc.platform, "machine",
                                  return_value="AMD64"):
            ok, msg = mgr.download_core()
        self.assertFalse(ok)
        self.assertIn("校验码对不上", msg)
        self.assertFalse(os.path.exists(mgr.core_path))

    def test_download_ok_with_digest(self):
        payload = b"MZ" + b"x" * 2_000_000
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr("mihomo-windows-amd64-compatible.exe", payload)
        blob = buf.getvalue()
        release = {"tag_name": "v9.9.9", "assets": [{
            "name": "mihomo-windows-amd64-compatible-v9.9.9.zip",
            "browser_download_url":
                "https://github.com/MetaCubeX/mihomo/releases/"
                "download/v9.9.9/x.zip",
            "digest": "sha256:" + hashlib.sha256(blob).hexdigest()}]}

        class Resp(io.BytesIO):
            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

        def fake_open(req, timeout=30):
            if "api.github.com" in req.full_url:
                return Resp(json.dumps(release).encode())
            return Resp(blob)

        mgr = clash_pc.ClashManager(
            data_dir=self.tmp.name,
            bundled_zip=os.path.join(self.tmp.name, "none.zip"),
            proxy_store=self.store, opener=fake_open)
        with mock.patch.object(clash_pc.platform, "system",
                               return_value="Windows"), \
                mock.patch.object(clash_pc.platform, "machine",
                                  return_value="AMD64"):
            ok, msg = mgr.download_core()
        self.assertTrue(ok, msg)
        self.assertTrue(os.path.isfile(mgr.core_path))


if __name__ == "__main__":
    unittest.main()
