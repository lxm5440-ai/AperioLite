# v2.1 手机连接配对测试：真起局域网服务，错码拒绝、正确码配对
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
