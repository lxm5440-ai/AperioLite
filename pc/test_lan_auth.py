# v2.2 手机连接配对测试：真起局域网服务，错码拒绝、正确码配对
import json, urllib.request, urllib.error
import ap2_pc as pc

cfg = pc.load_cfg()
cfg["phone_token"] = ""
link = pc.PhoneLink(cfg, lambda: [])
assert len(link.code) == 6 and link.code.isdigit()
assert link.start()
try:
    def post(path, obj):
        req = urllib.request.Request(
            f"http://127.0.0.1:{pc.PAIR_PORT}{path}",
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
assert pc.codespace_public_url() == \
    "https://automatic-adventure-abc-8765.app.github.dev"
del os.environ["CODESPACE_NAME"]
assert pc.codespace_public_url() == ""
assert pc.is_weak_pair_code("123456")
assert not pc.is_weak_pair_code(pc.new_pair_code())
print("test_codespace_url ok")
