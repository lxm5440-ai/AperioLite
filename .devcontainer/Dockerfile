# AP 电脑端云桌面：纯 Debian 官方源，不用任何 devcontainer feature。
# 原因：mcr.microsoft.com/devcontainers/python 自带 yarn 第三方源，
# 签名失效（NO_PUBKEY）后 desktop-lite feature 的 apt-get update 被拖死，
# Codespace 进恢复模式。纯 debian:bookworm-slim 只有 Debian 官方源，
# 没有 yarn/node 等第三方源，这个坑从根上不存在。
FROM debian:bookworm-slim

ENV DEBIAN_FRONTEND=noninteractive

# 桌面（fluxbox + TigerVNC + noVNC）、AP 电脑端运行依赖，一次装齐。
# python3-tk 与 /usr/bin/python3 同源，tkinter 不会错位。
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
      ca-certificates sudo git procps \
      python3 python3-tk python3-cryptography \
      fonts-noto-cjk \
      fluxbox xterm dbus-x11 x11-utils \
      tigervnc-standalone-server tigervnc-common tigervnc-tools \
      novnc websockify \
 && rm -rf /var/lib/apt/lists/*

# 构建时逐个验入口/图标/启动脚本用到的命令，缺哪个构建直接失败，
# 不再等容器起来才发现（vncpasswd 在 tigervnc-tools 里，漏装过一次，
# 密码文件生成 0 字节、VNC 认证失败）。
RUN for c in bash mkdir printf chmod rm pgrep sleep echo cat dirname pwd \
      Xtigervnc vncpasswd fluxbox websockify xterm dbus-launch xdpyinfo \
      git sudo python3; do \
      command -v "$c" >/dev/null 2>&1 || { echo "缺命令: $c"; exit 1; }; \
    done \
 && [ -f /usr/share/novnc/vnc.html ] || { echo "缺 noVNC 页面"; exit 1; } \
 && /usr/bin/python3 -c "import tkinter, cryptography" \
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
