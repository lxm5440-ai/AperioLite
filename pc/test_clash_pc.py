# v2.1 覆盖后：Clash 模块文件保留在仓库，本测试只确认入口不再依赖它也能导入
import ap2_pc as pc
assert pc.VERSION == "2.1"
print("test_clash_pc ok (clash module retained in repo)")
