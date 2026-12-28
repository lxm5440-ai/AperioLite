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
      tigervnc-standalone-server tigervnc-common \
      novnc websockify \
 && rm -rf /var/lib/apt/lists/*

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
