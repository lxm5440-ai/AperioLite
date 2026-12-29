# v2.4：Clash 已接进界面与遥控 kind
import ap2_pc as pc
assert pc.VERSION == "2.4"
assert pc.clash_pc is not None
ok, r = pc.execute("clash", "status")
assert ok and "核心" in r, r
ok, r = pc.execute("clash", "help")
assert ok and r
print("test_clash_pc ok")
