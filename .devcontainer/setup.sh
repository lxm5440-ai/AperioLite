#!/usr/bin/env bash
# 只放桌面图标，不再 apt 装东西：依赖已在 Dockerfile 里装齐，
# 这里失败也不挡容器创建。
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
mkdir -p "$HOME/Desktop" || true
cat > "$HOME/Desktop/AP电脑端.desktop" <<DESKTOP || true
[Desktop Entry]
Type=Application
Name=AP电脑端
Exec=xterm -e bash "$ROOT/.devcontainer/start-ap-pc.sh"
Terminal=false
Categories=Utility;
DESKTOP
chmod +x "$HOME/Desktop/AP电脑端.desktop" \
  "$ROOT/.devcontainer/start-ap-pc.sh" \
  "$ROOT/.devcontainer/check-desktop.sh" 2>/dev/null || true
/usr/bin/python3 -c "import tkinter; print('tkinter ok')" || echo "tkinter missing"
echo "setup done"
exit 0
