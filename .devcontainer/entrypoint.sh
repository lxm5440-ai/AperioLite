#!/usr/bin/env bash
# 云桌面启动：VNC(:1/5901) + fluxbox + noVNC(6080)，然后执行容器命令。
# 幂等：重复启动不重复拉服务；任何一步失败只打日志，不挡容器起来。
export DISPLAY="${DISPLAY:-:1}"
export HOME="${HOME:-/home/vscode}"

mkdir -p "$HOME/.vnc" "$HOME/Desktop" 2>/dev/null || true
if [ ! -f "$HOME/.vnc/passwd" ]; then
  printf 'vscode\n' | vncpasswd -f > "$HOME/.vnc/passwd" 2>/dev/null || true
  chmod 600 "$HOME/.vnc/passwd" 2>/dev/null || true
fi

# 清掉上次残留的锁，避免 Xtigervnc 因旧锁起不来
rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 2>/dev/null || true

if ! pgrep -x Xtigervnc >/dev/null 2>&1; then
  Xtigervnc :1 -geometry 1280x800 -depth 24 -rfbport 5901 \
    -PasswordFile "$HOME/.vnc/passwd" -localhost no \
    >"$HOME/.vnc/xtigervnc.log" 2>&1 &
fi

# 等 X 起来再开窗口管理器
for _ in 1 2 3 4 5 6 7 8 9 10; do
  [ -e /tmp/.X11-unix/X1 ] && break
  sleep 1
done

if ! pgrep -x fluxbox >/dev/null 2>&1; then
  DISPLAY=:1 fluxbox >"$HOME/.vnc/fluxbox.log" 2>&1 &
fi

if ! pgrep -f websockify >/dev/null 2>&1; then
  websockify --web=/usr/share/novnc 6080 localhost:5901 \
    >"$HOME/.vnc/websockify.log" 2>&1 &
fi

echo "云桌面启动中：noVNC 6080，密码 vscode"
exec "$@"
