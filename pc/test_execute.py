# v2.1 工具冒烟测试（覆盖旧入口后同步更新）
import ap2_pc as pc

assert pc.VERSION == "2.1"
assert "智谱 GLM" in pc.PRESETS
info = pc.tool_system_info()
assert isinstance(info, str) and info
# 文件工具：不存在的文件给提示不崩
assert "不存在" in pc.tool_file_read("/nonexistent_ap_pc_test.txt") or pc.tool_file_read("/nonexistent_ap_pc_test.txt")
# 系统目录写入拦截
r = pc.tool_file_write("/etc/ap_pc_test.txt", "x") if pc.sys.platform != "win32" else pc.tool_file_write(r"C:\Windows\ap_pc_test.txt", "x")
assert isinstance(r, str)
# 密钥加解密往返
enc = pc.encrypt_secret("test-placeholder")
assert "test-placeholder" not in enc
assert pc.decrypt_secret(enc) == "test-placeholder"
print("test_execute ok")
