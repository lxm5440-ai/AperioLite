#!/usr/bin/env bash
# 容错安装：任何一步失败都不阻断容器创建，能进桌面优先
sudo apt-get update -qq || true
sudo apt-get install -y -qq python3-tk fonts-noto-cjk || true

# 桌面一键图标：相对定位仓库根目录，不写死路径
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
mkdir -p "$HOME/Desktop" || true
cat > "$HOME/Desktop/AP电脑端.desktop" <<DESKTOP || true
[Desktop Entry]
Type=Application
Name=AP电脑端
Exec=bash -c "cd '$ROOT/pc' && DISPLAY=\${DISPLAY:-:1} python3 ap2_gui.py || DISPLAY=\${DISPLAY:-:1} python3 ap2_pc.py"
Terminal=false
Categories=Utility;
DESKTOP
chmod +x "$HOME/Desktop/AP电脑端.desktop" || true
echo "setup done (容错模式)"
exit 0
