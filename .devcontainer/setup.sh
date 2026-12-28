#!/usr/bin/env bash
# 容错安装：任何一步失败都不阻断容器创建
# 关键：apt 的 python3-tk 对应系统 /usr/bin/python3，不是镜像 /usr/local/bin/python3.12
sudo apt-get update -qq || true
sudo apt-get install -y -qq python3 python3-tk python3-cryptography fonts-noto-cjk x11-utils || true
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
mkdir -p "$HOME/Desktop" || true
cat > "$HOME/Desktop/AP电脑端.desktop" <<DESKTOP || true
[Desktop Entry]
Type=Application
Name=AP电脑端
Exec=bash "$ROOT/.devcontainer/start-ap-pc.sh"
Terminal=true
Categories=Utility;
DESKTOP
chmod +x "$HOME/Desktop/AP电脑端.desktop" "$ROOT/.devcontainer/start-ap-pc.sh" "$ROOT/.devcontainer/check-desktop.sh" || true
echo "setup done"; /usr/bin/python3 -c "import tkinter; print('tkinter ok')" || echo "tkinter missing"
exit 0
