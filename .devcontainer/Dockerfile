# AP 电脑端云桌面：纯 Debian 官方源，不用 devcontainer feature，
# 避免第三方 apt 源签名失效把 Codespace 拖进恢复模式。
FROM debian:bookworm-slim

ENV DEBIAN_FRONTEND=noninteractive

# 桌面：fluxbox 窗口管理 + pcmanfm 桌面图标（fluxbox 本身不显示
# ~/Desktop 图标，没它双击图标这条路不存在）+ TigerVNC + noVNC。
# AP 电脑端：python3-tk 界面、cryptography 中转加密、Pillow 截屏/
# 桌面预览、qrcode 配对二维码。gh 用来在 postStart 把转发端口
# 重新设为 Public（Codespaces 重启后端口可见性会重置为 Private，
# devcontainer.json 的 visibility 只在端口首次转发时生效）。
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
      ca-certificates sudo git gh procps \
      python3 python3-tk python3-cryptography python3-pil python3-qrcode \
      fonts-noto-cjk \
      fluxbox pcmanfm xterm dbus-x11 x11-utils \
      tigervnc-standalone-server tigervnc-common tigervnc-tools \
      novnc websockify \
 && rm -rf /var/lib/apt/lists/*

# 构建时逐个验脚本用到的命令，缺哪个构建直接失败，
# 不等容器起来才发现。
RUN for c in bash mkdir printf chmod rm pgrep sleep cat dirname pwd \
      Xtigervnc vncpasswd fluxbox pcmanfm websockify xterm dbus-launch \
      xdpyinfo git gh sudo python3 flock nohup setsid; do \
      command -v "$c" >/dev/null 2>&1 || { echo "缺命令: $c"; exit 1; }; \
    done \
 && [ -f /usr/share/novnc/vnc.html ] || { echo "缺 noVNC 页面"; exit 1; } \
 && /usr/bin/python3 -c "import tkinter, cryptography, PIL.ImageGrab, qrcode" \
 && gh codespace ports visibility --help >/dev/null \
 && echo "桌面命令齐全"

# vscode 用户（Codespaces 约定），免密 sudo
RUN useradd -m -s /bin/bash -u 1000 vscode \
 && echo "vscode ALL=(ALL) NOPASSWD:ALL" > /etc/sudoers.d/vscode \
 && chmod 0440 /etc/sudoers.d/vscode

COPY entrypoint.sh /usr/local/bin/ap-desktop-entrypoint.sh
RUN chmod +x /usr/local/bin/ap-desktop-entrypoint.sh

USER vscode
ENV DISPLAY=:1 HOME=/home/vscode
ENTRYPOINT ["/usr/local/bin/ap-desktop-entrypoint.sh"]
CMD ["sleep", "infinity"]
