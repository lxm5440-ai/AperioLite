# v2.2 手机连接配对测试：真起局域网服务，错码拒绝、正确码配对
import json, urllib.request, urllib.error
import ap2_gui as gui
import ap2_pc as pc
import ap2_transport as _tr

cfg = gui.load_cfg()
cfg["phone_token"] = ""
link = gui.PhoneLink(cfg, lambda: [])
assert len(link.code) == 6 and link.code.isdigit()
assert link.start()
try:
    def post(path, obj):
        req = urllib.request.Request(
            f"http://127.0.0.1:{gui.PAIR_PORT}{path}",
            data=json.dumps(obj).encode(),
            headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=5) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())
    code, _ = post("/pair", {"code": "000000" if link.code != "000000" else "111111"})
    assert code == 403, code
    code, body = post("/pair", {"code": link.code, "device": "test"})
    assert code == 200 and body.get("token"), body
finally:
    if link.server:
        link.server.shutdown()
print("test_lan_auth ok")

# 云电脑转发地址：有 CODESPACE_NAME 才拼，没有返回空
import os
os.environ["CODESPACE_NAME"] = "automatic-adventure-abc"
os.environ.pop("GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN", None)
assert _tr.codespace_public_url() == \
    "https://automatic-adventure-abc-8765.app.github.dev"
del os.environ["CODESPACE_NAME"]
assert _tr.codespace_public_url() == ""
assert pc.is_weak_pair_code("123456")
assert not pc.is_weak_pair_code(pc.new_pair_code())
assert pc.PAIR_CODE_LENGTH == pc.ap2_protocol.CONSTANTS["pair_code_length"]
assert len(pc.new_pair_code()) == pc.PAIR_CODE_LENGTH
assert set(pc.new_pair_code()) <= set(pc.PAIR_CODE_ALPHABET)
assert pc.LAN_PORT == pc.ap2_protocol.CONSTANTS["lan_port"]
print("test_codespace_url ok")

# 手机新版配对同协议：签名 GET /ping 与 /capabilities 必须 200
# 且响应签名可验（2026-12-28 云电脑配对失败实为端口变私有跳
# GitHub 登录页，协议本身对齐；此用例防以后再误判 HMAC 不对）
import hashlib, threading
import ap2_transport as tr
pc.CFG["pair_code"] = "TESTCODE12345678"
_srv = tr.LanServer(("127.0.0.1", 0), tr.LanHandler)
_base = "http://127.0.0.1:%d" % _srv.server_address[1]
threading.Thread(target=_srv.serve_forever, daemon=True).start()
try:
    for _path in ("/ping", "/capabilities"):
        _h = tr._lan_headers("TESTCODE12345678", "GET", _path)
        _req = urllib.request.Request(
            _base + _path, headers=_h)
        with urllib.request.urlopen(_req, timeout=10) as _r:
            _body = _r.read()
            _exp = tr._lan_sign_response(
                "TESTCODE12345678", "GET", _path, _h["X-AP2-Nonce"],
                _r.status, hashlib.sha256(_body).hexdigest())
            assert _r.status == 200, (_path, _r.status)
            assert _r.headers.get("X-AP2-Response-Signature") == _exp, _path
            if _path == "/capabilities":
                assert _r.headers.get("Content-Type", "").startswith(
                    "application/json"), _r.headers.get("Content-Type")
                _caps = json.loads(_body.decode("utf-8"))
                assert _caps.get("protocol") == pc.ap2_protocol.PROTOCOL_VERSION
                assert _caps.get("version") == pc.PC_VERSION
                assert isinstance(_caps.get("capabilities"), list)
                assert "routes" in _caps and "lan" in _caps["routes"]
                assert _caps.get("confirm_required") == sorted(
                    pc.ap2_protocol.CONFIRM_REQUIRED)
    # 文件通过独立二进制端点传输；响应 MIME、文件名与内容哈希均验签。
    import tempfile
    from urllib.parse import quote
    with tempfile.NamedTemporaryFile(delete=False, suffix=".txt") as _file:
        _file.write("AP2 file download test\n".encode("utf-8"))
        _file_path = _file.name
    try:
        _download_path = "/download?path=" + quote(_file_path, safe="")
        _download_headers = tr._lan_headers(
            "TESTCODE12345678", "GET", _download_path)
        _download_req = urllib.request.Request(
            _base + _download_path,
            headers=_download_headers)
        with urllib.request.urlopen(_download_req, timeout=10) as _download:
            _download_body = _download.read()
            _download_sig = tr._lan_sign_response(
                "TESTCODE12345678", "GET", _download_path,
                _download_headers["X-AP2-Nonce"], _download.status,
                hashlib.sha256(_download_body).hexdigest())
            assert _download.status == 200
            assert _download_body == b"AP2 file download test\n"
            assert _download.headers.get("Content-Type").startswith("text/plain")
            assert "filename*=UTF-8''" in _download.headers.get(
                "Content-Disposition", "")
            assert _download.headers.get(
                "X-AP2-Response-Signature") == _download_sig
    finally:
        os.unlink(_file_path)
    # LAN 命令回执与 requestId 双端契约：同号重试只执行一次，
    # 同号不同内容必须冲突，且所有结构化回执都验签。
    import uuid
    _original_execute = pc.execute
    _calls = []

    def _fake_execute(kind, text, confirmed):
        _calls.append((kind, text, confirmed))
        return True, "fake-result-%d" % len(_calls)

    pc.execute = _fake_execute
    try:
        _request_id = uuid.uuid4().hex

        def _post_command(command_text):
            _payload = json.dumps({
                "kind": "status", "text": command_text,
                "confirmed": False, "requestId": _request_id
            }).encode("utf-8")
            _headers = tr._lan_headers(
                "TESTCODE12345678", "POST", "/command", _payload)
            _request = urllib.request.Request(
                _base + "/command",
                data=_payload, headers=_headers, method="POST")
            try:
                with urllib.request.urlopen(_request, timeout=10) as _r:
                    return _r.status, _r.headers, _r.read(), _headers
            except urllib.error.HTTPError as _e:
                return _e.code, _e.headers, _e.read(), _headers

        _status, _headers, _body, _sent = _post_command("first")
        _response_sig = tr._lan_sign_response(
            "TESTCODE12345678", "POST", "/command",
            _sent["X-AP2-Nonce"], _status,
            hashlib.sha256(_body).hexdigest())
        assert _headers.get("X-AP2-Response-Signature") == _response_sig
        _first = json.loads(_body.decode("utf-8"))
        assert _first.get("requestId") == _request_id
        assert _first.get("result") == "fake-result-1"

        _status2, _headers2, _body2, _sent2 = _post_command("first")
        _sig2 = tr._lan_sign_response(
            "TESTCODE12345678", "POST", "/command",
            _sent2["X-AP2-Nonce"], _status2,
            hashlib.sha256(_body2).hexdigest())
        assert _headers2.get("X-AP2-Response-Signature") == _sig2
        _replay = json.loads(_body2.decode("utf-8"))
        assert _status2 == 200 and _replay == _first
        assert len(_calls) == 1, _calls

        _status3, _headers3, _body3, _sent3 = _post_command("different")
        _sig3 = tr._lan_sign_response(
            "TESTCODE12345678", "POST", "/command",
            _sent3["X-AP2-Nonce"], _status3,
            hashlib.sha256(_body3).hexdigest())
        assert _headers3.get("X-AP2-Response-Signature") == _sig3
        _conflict = json.loads(_body3.decode("utf-8"))
        assert _status3 == 409 and _conflict.get("requestId") == _request_id
        assert len(_calls) == 1, _calls
    finally:
        pc.execute = _original_execute
finally:
    _srv.shutdown()
print("test_signed_pair_ping_and_idempotent_command ok")
