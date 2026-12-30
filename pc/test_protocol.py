# v2.7 覆盖后：protocol.json 保留，手机-PC 协议契约由 tools/check_pc_protocol.py 校验
import json, os
p = os.path.join(os.path.dirname(os.path.abspath(__file__)), "protocol.json")
if os.path.exists(p):
    json.load(open(p, encoding="utf-8"))
import ap2_pc as pc
assert tuple(int(x) for x in pc.VERSION.split(".")) >= (2, 7)
# Failed atomic upload commits must remove their reserved empty destination.
transport_source = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "ap2_transport.py"), encoding="utf-8").read()
assert "placeholder_created = True" in transport_source
assert "if placeholder_created and dest and os.path.exists(dest):" in transport_source
assert "os.path.getsize(dest) == 0" in transport_source
print("test_protocol ok")
