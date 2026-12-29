# v2.7 覆盖后：protocol.json 保留，手机-PC 协议契约由 tools/check_pc_protocol.py 校验
import json, os
p = os.path.join(os.path.dirname(os.path.abspath(__file__)), "protocol.json")
if os.path.exists(p):
    json.load(open(p, encoding="utf-8"))
import ap2_pc as pc
assert pc.VERSION == "2.7"
print("test_protocol ok")
