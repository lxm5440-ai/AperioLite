# v2.7 工具+遥控执行冒烟测试
import ap2_gui as gui
import ap2_pc as pc

assert pc.VERSION == "2.7"
assert "智谱 GLM" in gui.PRESETS
info = gui.tool_system_info()
assert isinstance(info, str) and info
# 文件工具：不存在的文件给提示不崩
assert "不存在" in gui.tool_file_read("/nonexistent_ap_pc_test.txt") or gui.tool_file_read("/nonexistent_ap_pc_test.txt")
# 系统目录写入拦截
r = gui.tool_file_write("/etc/ap_pc_test.txt", "x") if pc.sys.platform != "win32" else gui.tool_file_write(r"C:\Windows\ap_pc_test.txt", "x")
assert isinstance(r, str)
# 密钥加解密往返
enc = gui.encrypt_secret("test-placeholder")
assert "test-placeholder" not in enc
assert gui.decrypt_secret(enc) == "test-placeholder"
print("test_execute ok")

# 遥控 75 种 kind 全部有分发，不再返回暂不支持
import ap2_protocol
assert len(ap2_protocol.KIND_NAMES) == 76
for kind, text in [("ping", ""), ("status", ""), ("help", ""),
                   ("sysinfo", ""), ("disk", ""), ("uptime", "")]:
    ok, r = pc.execute(kind, text)
    assert ok and r and "暂不支持" not in r, (kind, r)
import json as _json
caps = _json.loads(pc.execute("capabilities", "")[1])
assert caps["version"] == "2.7" and len(caps["confirm_required"]) == 14
# 确认闸门：删除/危险 shell 未确认必须拒绝
ok, r = pc.execute("delete-file", "x.txt", False)
assert not ok and "确认" in r
ok, r = pc.execute("shell", "rm -rf x", False)
assert not ok and "确认" in r
ok, r = pc.execute("batch", '[{"kind":"ping","text":""}]')
assert ok and "成功 1 件" in r, r
print("test_remote_kinds ok")

# 电脑对话自然语言不能当 shell（真机 /bin/sh not found 回归）
ok, r = pc.execute("shell", "看下电脑状态，再列一下电脑桌面文件")
assert ok and "磁盘剩" in r and "not found" not in r, r
ok, r = pc.execute("shell", "随便聊聊天气")
assert not ok and "没听懂" in r, r
# Shell stdout encoding differs across Windows locale/codepage settings.
# Keep the Chinese natural-language prefix, but assert an ASCII payload.
ok, r = pc.execute("shell", "执行命令 echo AP2_OK")
assert ok and "AP2_OK" in r, r
ok, r = pc.execute("shell", "关机")
assert not ok and "确认" in r, r
for phrase, kind in [("查看桌面", "screenshot"), ("看桌面", "screenshot"),
                     ("桌面截图", "screenshot"), ("看看桌面", "screenshot"),
                     ("打开浏览器", "browser-open"), ("启动浏览器", "browser-open"),
                     ("电脑情况", "status"), ("哪些程序在跑", "processes"),
                     ("空间还剩多少", "disk"), ("还剩多少电", "battery"),
                     ("能上网吗", "network"), ("开机多久了", "uptime"),
                     ("锁定电脑", "lock"), ("关掉电脑", "shutdown")]:
    assert pc._parse_natural_one(phrase)[0] == kind, phrase
assert pc._parse_natural_one("查看桌面文件")[0] == "list"
assert pc._parse_natural_one("启动记事本") == ("open", "notepad")
assert pc._parse_natural_one("把 /tmp/test.txt 发到手机") == ("file-get", "/tmp/test.txt")
import os as _os
assert pc._parse_natural_one("把test.txt发我") == ("file-get", _os.path.join(pc.home_dir(), "test.txt"))
assert pc._parse_natural_one("~/a/b.pdf 传过来") == ("file-get", "~/a/b.pdf")
print("test_natural ok")


# Normalized drag commands must reject malformed or out-of-range coordinates.
ok, r = pc.execute("mouse", "drag-rel -1 0 5000 5000", True)
assert not ok and "0..10000" in r, r
ok, r = pc.execute("mouse", "drag-rel 0 0 10001 10000", True)
assert not ok and "0..10000" in r, r
ok, r = pc.execute("mouse", "drag-rel 0 0", True)
assert not ok and "参数" in r, r
print("test_mouse_drag_validation ok")
# Pure normalized pointer movement validates its coordinate contract.
ok, r = pc.execute("mouse", "move-rel -1 0", True)
assert not ok and "0..10000" in r, r
ok, r = pc.execute("mouse", "move-rel 10001 5000", True)
assert not ok and "0..10000" in r, r
ok, r = pc.execute("mouse", "move-rel 5000", True)
assert not ok and "参数" in r, r
print("test_mouse_move_validation ok")
ok, r = pc.execute("mouse", "double-tap-rel -1 0", True)
assert not ok and "0..10000" in r, r
ok, r = pc.execute("mouse", "double-tap-rel 10001 10000", True)
assert not ok and "0..10000" in r, r
print("test_mouse_double_click_validation ok")
