#!/usr/bin/env python3
# AP2 电脑端局域网 HMAC 签名防重放自测：纯逻辑 + 真 HTTP 服务
# （回环口随机端口，不联网、不执行危险命令，上传只进临时 HOME）。
# 跨语言向量与 Kotlin LanAuthTest 同一组数。
# 跑法：python3 test_lan_auth.py（或 python -m unittest test_lan_auth -v）
import hashlib
import http.client
import json
import os
import sys
import tempfile
import threading
import time
import unittest

_TMP = tempfile.mkdtemp(prefix="ap2-pc-lanauth-test-")
os.environ["HOME"] = _TMP
os.environ["USERPROFILE"] = _TMP
os.environ["AP2_PC_LOG"] = os.path.join(_TMP, "ap2_pc.log")
os.environ["AP2_PC_DATA_DIR"] = _TMP  # 记忆/插件别写进真实 pc 目录
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import ap2_pc  # noqa: E402


def setUpModule():
    # 与 test_execute 同进程跑时互相改 HOME：开跑前切回自己的临时目录
    os.environ["HOME"] = _TMP
    os.environ["USERPROFILE"] = _TMP
    os.environ["AP2_PC_LOG"] = os.path.join(_TMP, "ap2_pc.log")
    os.environ["AP2_PC_DATA_DIR"] = _TMP

SECRET = "12345678"
TS = 1_700_000_000_000
NONCE = "0123456789abcdef0123456789abcdef"
BODY = b'{"kind":"ping"}'


class TestLanAuthLogic(unittest.TestCase):
    def test_cross_language_vector(self):
        self.assertEqual(
            ap2_pc._lan_derive_key(SECRET, "pair").hex(),
            "39d4f928efd31add4455135a2715fc3cc1768bc98c698ffa19"
            "b5b919b415c3c8")
        body_hash = hashlib.sha256(BODY).hexdigest()
        self.assertEqual(
            body_hash,
            "0f60140b408057470bf3d9c055aeb8a8580c4eb182d76e06a9"
            "eda55d710a9b5c")
        self.assertEqual(
            ap2_pc._lan_sign(SECRET, "POST", "/command", TS, NONCE,
                             body_hash),
            "db08d644aad1a31a10b652b8e95dcdbd2868418d05c796d63795"
            "a679c547e32a")

    def test_headers_hide_secret_and_verify_ok(self):
        headers = ap2_pc._lan_headers(SECRET, "POST", "/command",
                                      BODY, ts_ms=TS, nonce=NONCE)
        self.assertNotIn(SECRET, headers.values())
        fail, nonce = ap2_pc._lan_verify(
            SECRET, "POST", "/command", headers, now_ms=TS)
        self.assertIsNone(fail)
        self.assertEqual(nonce, NONCE)

    def test_tamper_and_wrong_secret(self):
        headers = ap2_pc._lan_headers(SECRET, "POST", "/command",
                                      BODY, ts_ms=TS, nonce="a" * 32)
        fail, _ = ap2_pc._lan_verify(SECRET, "POST", "/upload",
                                     headers, now_ms=TS)
        self.assertEqual(fail, "bad_signature")
        fail, _ = ap2_pc._lan_verify(SECRET, "GET", "/command",
                                     headers, now_ms=TS)
        self.assertEqual(fail, "bad_signature")
        fail, _ = ap2_pc._lan_verify("87654321", "POST", "/command",
                                     headers, now_ms=TS)
        self.assertEqual(fail, "bad_signature")

    def test_time_window_and_replay(self):
        headers = ap2_pc._lan_headers(SECRET, "POST", "/command",
                                      BODY, ts_ms=TS, nonce="b" * 32)
        fail, _ = ap2_pc._lan_verify(
            SECRET, "POST", "/command", headers,
            now_ms=TS + ap2_pc.LAN_AUTH_WINDOW_MS + 1)
        self.assertEqual(fail, "stale")
        fail, _ = ap2_pc._lan_verify(
            SECRET, "POST", "/command", headers,
            now_ms=TS - ap2_pc.LAN_AUTH_WINDOW_MS - 1)
        self.assertEqual(fail, "stale")
        # 窗内边界放行，同一签名再来是重放
        fail, _ = ap2_pc._lan_verify(
            SECRET, "POST", "/command", headers,
            now_ms=TS + ap2_pc.LAN_AUTH_WINDOW_MS)
        self.assertIsNone(fail)
        fail, _ = ap2_pc._lan_verify(
            SECRET, "POST", "/command", headers,
            now_ms=TS + ap2_pc.LAN_AUTH_WINDOW_MS)
        self.assertEqual(fail, "replay")

    def test_bad_signature_does_not_burn_nonce(self):
        bad = ap2_pc._lan_headers("87654321", "POST", "/command",
                                  BODY, ts_ms=TS, nonce="c" * 32)
        fail, _ = ap2_pc._lan_verify(SECRET, "POST", "/command",
                                     bad, now_ms=TS)
        self.assertEqual(fail, "bad_signature")
        good = ap2_pc._lan_headers(SECRET, "POST", "/command",
                                   BODY, ts_ms=TS, nonce="c" * 32)
        fail, _ = ap2_pc._lan_verify(SECRET, "POST", "/command",
                                     good, now_ms=TS)
        self.assertIsNone(fail)

    def test_bad_format(self):
        headers = ap2_pc._lan_headers(SECRET, "POST", "/command",
                                      BODY, ts_ms=TS, nonce="d" * 32)
        headers["X-AP2-Auth-Version"] = "2"
        fail, _ = ap2_pc._lan_verify(SECRET, "POST", "/command",
                                     headers, now_ms=TS)
        self.assertEqual(fail, "bad_format")
        headers = ap2_pc._lan_headers(SECRET, "POST", "/command",
                                      BODY, ts_ms=TS, nonce="short")
        fail, _ = ap2_pc._lan_verify(SECRET, "POST", "/command",
                                     headers, now_ms=TS)
        self.assertEqual(fail, "bad_format")

    def test_response_signature(self):
        body_hash = hashlib.sha256(b'{"ok":true}').hexdigest()
        sig = ap2_pc._lan_sign_response(SECRET, "POST", "/command",
                                        NONCE, 200, body_hash)
        self.assertEqual(
            sig,
            ap2_pc._lan_sign_response(SECRET, "POST", "/command",
                                      NONCE, 200, body_hash))
        self.assertNotEqual(
            sig,
            ap2_pc._lan_sign_response(SECRET, "POST", "/command",
                                      NONCE, 500, body_hash))
        self.assertNotEqual(
            sig,
            ap2_pc._lan_sign_response("87654321", "POST", "/command",
                                      NONCE, 200, body_hash))


class TestLanHandlerHttp(unittest.TestCase):
    """真起 LanServer（回环随机端口）走完整鉴权链。"""

    @classmethod
    def setUpClass(cls):
        ap2_pc.CFG = {"pair_code": SECRET}
        ap2_pc._lan_fails[:] = [0, 0.0, 0.0]
        cls.server = ap2_pc.LanServer(("127.0.0.1", 0),
                                      ap2_pc.LanHandler)
        cls.port = cls.server.server_address[1]
        cls.thread = threading.Thread(target=cls.server.serve_forever,
                                      daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def _req(self, method, path, body=b"", headers=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port,
                                          timeout=10)
        conn.request(method, path, body=body, headers=headers or {})
        resp = conn.getresponse()
        data = resp.read()
        hdrs = {k.lower(): v for k, v in resp.getheaders()}
        conn.close()
        return resp.status, hdrs, data

    def _signed(self, method, path, body=b"", **kw):
        return ap2_pc._lan_headers(SECRET, method, path, body, **kw)

    def test_signed_ping_and_response_signature(self):
        headers = self._signed("GET", "/ping")
        status, hdrs, data = self._req("GET", "/ping", headers=headers)
        self.assertEqual(status, 200)
        self.assertTrue(data.decode().startswith("电脑在线"))
        self.assertEqual(hdrs.get("x-ap2-auth"), "hmac-v1")
        expected = ap2_pc._lan_sign_response(
            SECRET, "GET", "/ping", headers["X-AP2-Nonce"], 200,
            hashlib.sha256(data).hexdigest())
        self.assertEqual(hdrs.get("x-ap2-response-signature"),
                         expected)

    def test_signed_command_ok(self):
        body = json.dumps({"kind": "ping", "text": "",
                           "confirmed": True,
                           "requestId": "test-req-0001"}).encode()
        headers = self._signed("POST", "/command", body)
        headers["Content-Type"] = "application/json"
        status, hdrs, data = self._req("POST", "/command", body,
                                       headers)
        self.assertEqual(status, 200)
        self.assertTrue(json.loads(data)["ok"])
        self.assertEqual(hdrs.get("x-ap2-auth"), "hmac-v1")

    def test_replay_rejected(self):
        headers = self._signed("GET", "/ping")
        status, _, _ = self._req("GET", "/ping", headers=headers)
        self.assertEqual(status, 200)
        status, _, data = self._req("GET", "/ping", headers=headers)
        self.assertEqual(status, 401)
        self.assertIn("防重放", data.decode())

    def test_stale_rejected(self):
        old = int(time.time() * 1000) - ap2_pc.LAN_AUTH_WINDOW_MS - 1000
        headers = self._signed("GET", "/ping", ts_ms=old)
        status, _, data = self._req("GET", "/ping", headers=headers)
        self.assertEqual(status, 401)
        self.assertIn("±5分钟", data.decode())

    def test_tampered_body_rejected_not_executed(self):
        body = json.dumps({"kind": "ping", "text": "",
                           "confirmed": True}).encode()
        headers = self._signed("POST", "/command", body)
        evil = json.dumps({"kind": "shell", "text": "echo pwned",
                           "confirmed": True}).encode()
        status, _, data = self._req("POST", "/command", evil, headers)
        self.assertEqual(status, 400)
        self.assertIn("签名与正文对不上", data.decode())

    def test_legacy_plaintext_off_by_default(self):
        # 明文兼容默认关：原文码对了也不放行，明说去哪开
        status, _, data = self._req(
            "GET", "/ping", headers={"X-AP2-Pair-Code": SECRET})
        self.assertEqual(status, 403)
        self.assertIn("明文兼容未开启", data.decode())

    def test_legacy_plaintext_explicit_downgrade(self):
        ap2_pc.CFG["allow_legacy_plaintext"] = True
        try:
            status, hdrs, data = self._req(
                "GET", "/ping", headers={"X-AP2-Pair-Code": SECRET})
        finally:
            ap2_pc.CFG.pop("allow_legacy_plaintext", None)
        self.assertEqual(status, 200)
        self.assertEqual(hdrs.get("x-ap2-auth"), "legacy-plaintext")
        self.assertNotIn("x-ap2-response-signature", hdrs)

    def test_new_pair_code_strong_and_weak_detection(self):
        for _ in range(20):
            code = ap2_pc.new_pair_code()
            self.assertEqual(len(code), 16)
            self.assertTrue(all(c in ap2_pc.PAIR_CODE_ALPHABET
                                for c in code))
            self.assertFalse(ap2_pc.is_weak_pair_code(code))
        self.assertTrue(ap2_pc.is_weak_pair_code("12345678"))
        self.assertTrue(ap2_pc.is_weak_pair_code("abc123"))
        self.assertFalse(ap2_pc.is_weak_pair_code("ABCD2345EFGH6789"))

    def test_mixed_signed_and_plaintext_rejected(self):
        headers = self._signed("GET", "/ping")
        headers["X-AP2-Pair-Code"] = SECRET
        status, _, data = self._req("GET", "/ping", headers=headers)
        self.assertEqual(status, 400)
        self.assertIn("不能混用", data.decode())

    def test_partial_signature_rejected(self):
        status, _, _ = self._req(
            "GET", "/ping",
            headers={"X-AP2-Signature": "0" * 64})
        self.assertEqual(status, 400)

    def test_no_auth_and_wrong_code_rejected(self):
        status, hdrs, _ = self._req("GET", "/ping")
        self.assertEqual(status, 403)
        self.assertEqual(hdrs.get("x-ap2-auth"), "none")
        status, _, _ = self._req(
            "GET", "/ping", headers={"X-AP2-Pair-Code": "00000000"})
        self.assertEqual(status, 403)

    def test_signed_upload_and_hash_mismatch(self):
        body = b"hello-lan-auth"
        path = "/upload?filename=lan-auth-test.txt"
        headers = self._signed("POST", path, body)
        status, hdrs, data = self._req("POST", path, body, headers)
        self.assertEqual(status, 200)
        self.assertEqual(hdrs.get("x-ap2-auth"), "hmac-v1")
        saved = os.path.join(ap2_pc.recv_dir(), "lan-auth-test.txt")
        with open(saved, "rb") as f:
            self.assertEqual(f.read(), body)
        # 声明哈希与实发不一致：拒收且不落盘
        path2 = "/upload?filename=lan-auth-evil.txt"
        headers2 = self._signed("POST", path2, b"declared")
        status, _, data = self._req("POST", path2, b"actual!!",
                                    headers2)
        self.assertEqual(status, 400)
        self.assertFalse(os.path.exists(
            os.path.join(ap2_pc.recv_dir(), "lan-auth-evil.txt")))


if __name__ == "__main__":
    unittest.main()
