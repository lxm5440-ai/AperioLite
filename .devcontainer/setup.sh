#!/usr/bin/env bash
# 桌面图标 + 脚本可执行位。postCreate 和每次 postStart 都跑：
# HOME 被重置/图标被删后下次启动自动补回。依赖已在 Dockerfile
# 装齐，这里不 apt、不失败挡容器。
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
mkdir -p "$HOME/Desktop" "$HOME/.ap-pc" || true

cat > "$HOME/Desktop/AP电脑端.desktop" <<DESKTOP || true
[Desktop Entry]
Type=Application
Name=AP电脑端
Comment=启动 AP 电脑端（手机配对遥控 8765）
Exec=xterm -e bash "$ROOT/.devcontainer/start-ap-pc.sh"
Icon=computer
Terminal=false
Categories=Utility;
DESKTOP

cat > "$HOME/Desktop/AP状态检查.desktop" <<DESKTOP || true
[Desktop Entry]
Type=Application
Name=AP状态检查
Comment=看云桌面/电脑端/端口到底起没起来
Exec=xterm -hold -e bash "$ROOT/.devcontainer/check-desktop.sh"
Icon=utilities-terminal
Terminal=false
Categories=Utility;
DESKTOP

chmod +x "$HOME/Desktop/AP电脑端.desktop" \
  "$HOME/Desktop/AP状态检查.desktop" \
  "$ROOT/.devcontainer/"*.sh 2>/dev/null || true

/usr/bin/python3 -c "import tkinter; print('tkinter ok')" || echo "tkinter missing"
echo "setup done"
exit 0
