"""Regression checks for AP keep-awake behavior when the monitor is off."""
import ap2_pc as pc

assert pc._ES_CONTINUOUS == 0x80000000
assert pc._ES_SYSTEM_REQUIRED == 0x00000001
assert "_ES_DISPLAY_REQUIRED" not in open(pc.__file__, encoding="utf-8").read()
if not pc.IS_WIN:
    assert pc.keep_awake_for_remote() is False
print("test_power_management ok")
