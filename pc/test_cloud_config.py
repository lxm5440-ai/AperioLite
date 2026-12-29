# 云电脑（Codespaces）配对稳定性回归测试：只读仓库配置，不起服务。
# 防的回归：端口漏写 public 重启变私有跳登录、启动脚本跑无入口的
# ap2_gui.py 立刻退出、没监督保活、fluxbox 无桌面图标管理器。

import json
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEV = ROOT / ".devcontainer"

cfg = json.loads((DEV / "devcontainer.json").read_text(encoding="utf-8"))
assert cfg["forwardPorts"] == [6080, 8765], cfg["forwardPorts"]
for port in ("6080", "8765"):
    attrs = cfg["portsAttributes"][port]
    assert attrs["visibility"] == "public", (port, attrs)
    assert attrs["protocol"] == "http", (port, attrs)
assert "post-start.sh" in cfg["postStartCommand"], cfg["postStartCommand"]
assert cfg["containerEnv"]["DISPLAY"] == ":1"

start = (DEV / "start-ap-pc.sh").read_text(encoding="utf-8")
assert "ap2_pc.py" in start
assert "ap2_gui.py ||" not in start and "$PY ap2_gui.py" not in start

for name in ("post-start.sh", "supervise-ap-pc.sh", "make-ports-public.sh",
             "setup.sh", "check-desktop.sh", "entrypoint.sh"):
    assert (DEV / name).is_file(), name

sup = (DEV / "supervise-ap-pc.sh").read_text(encoding="utf-8")
assert "ap2_pc.py" in sup and "8765" in sup and "flock" in sup

ports = (DEV / "make-ports-public.sh").read_text(encoding="utf-8")
assert '"${port}:public"' in ports and '\\${port}' not in ports
assert "CODESPACE_NAME" in ports

docker = (DEV / "Dockerfile").read_text(encoding="utf-8")
for pkg in ("pcmanfm", "gh", "python3-pil", "python3-tk"):
    assert pkg in docker, pkg

entry = (DEV / "entrypoint.sh").read_text(encoding="utf-8")
assert "pcmanfm --desktop" in entry
assert "-localhost yes" in entry
assert "AP2_VNC_PASSWORD" in entry and "secrets.choice" in entry
assert "printf 'vscode" not in entry and "密码 vscode" not in entry
assert "password.txt" in entry
readme = (DEV / "README.md").read_text(encoding="utf-8")
assert "password.txt" in readme and "密码 vscode" not in readme

gitignore = (ROOT / "pc" / ".gitignore").read_text(encoding="utf-8")
for name in ("ap2_pc_config.json", "ap_pc_config.json"):
    assert name in gitignore, name

print("test_cloud_config ok")
