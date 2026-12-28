#!/usr/bin/env bash
set -e
# 安装 tkinter 和中文字体（界面中文不乱码）
sudo apt-get update -qq
sudo apt-get install -y -qq python3-tk fonts-noto-cjk >/dev/null
# 桌面一键启动快捷方式
mkdir -p "$HOME/Desktop"
cat > "$HOME/Desktop/AP电脑端.desktop" <<'EOF'
[Desktop Entry]
Type=Application
Name=AP电脑端
Comment=启动 AP 电脑端界面
Exec=bash -c "cd /workspaces/AperioLite/pc && DISPLAY=:1 python3 ap2_pc.py"
Terminal=false
Categories=Utility;
EOF
chmod +x "$HOME/Desktop/AP电脑端.desktop"
echo "AP云桌面准备好：打开6080端口的桌面，双击 AP电脑端 图标启动。"
