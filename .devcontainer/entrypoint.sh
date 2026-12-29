#!/usr/bin/env bash
# 云桌面启动：VNC(:1/5901 只听本机) + fluxbox + pcmanfm 桌面图标
# + noVNC(6080)，然后执行容器命令。幂等：重复执行不重复拉服务，
# 也不删正在运行的 X 的锁。失败不挡容器起来，但全部留痕到
# ~/.vnc/entrypoint.log。
export DISPLAY="${DISPLAY:-:1}"
export HOME="${HOME:-/home/vscode}"
LOG="$HOME/.vnc/entrypoint.log"
mkdir -p "$HOME/.vnc" "$HOME/Desktop"
log() { echo "[云桌面] $*" | tee -a "$LOG"; }

for c in vncpasswd Xtigervnc fluxbox pcmanfm websockify pgrep dbus-launch; do
  command -v "$c" >/dev/null 2>&1 || log "错误：缺命令 $c，桌面可能起不来"
done

# dbus 会话：pcmanfm 桌面图标需要，没有就现起一个并导出给子进程
if [ -z "${DBUS_SESSION_BUS_ADDRESS:-}" ] && command -v dbus-launch >/dev/null 2>&1; then
  eval "$(dbus-launch --sh-syntax 2>>"$LOG")" || log "错误：dbus 会话启动失败"
  export DBUS_SESSION_BUS_ADDRESS DBUS_SESSION_BUS_PID
fi

# VNC 密码不再使用仓库公开的固定 vscode。
# 首次启动生成随机 8 位密码（TigerVNC 传统认证只使用前 8 位），
# 保存到仅当前用户可读的文件；也可通过 Codespaces secret AP2_VNC_PASSWORD 指定。
VNC_PASSWORD_FILE="$HOME/.vnc/password.txt"
if [ ! -s "$VNC_PASSWORD_FILE" ]; then
  if [ -n "${AP2_VNC_PASSWORD:-}" ]; then
    VNC_PASSWORD="$AP2_VNC_PASSWORD"
    if [ "${#VNC_PASSWORD}" -lt 8 ]; then
      log "错误：AP2_VNC_PASSWORD 至少需要 8 个字符"
      exit 1
    fi
    VNC_PASSWORD="${VNC_PASSWORD:0:8}"
  else
    VNC_PASSWORD="$(/usr/bin/python3 -c 'import secrets,string; print("".join(secrets.choice(string.ascii_letters+string.digits) for _ in range(8)))')"
  fi
  (umask 077; printf '%s\n' "$VNC_PASSWORD" > "$VNC_PASSWORD_FILE")
fi
if [ ! -s "$HOME/.vnc/passwd" ]; then
  if vncpasswd -f < "$VNC_PASSWORD_FILE" > "$HOME/.vnc/passwd.tmp" 2>>"$LOG" \
     && [ -s "$HOME/.vnc/passwd.tmp" ]; then
    mv "$HOME/.vnc/passwd.tmp" "$HOME/.vnc/passwd"
    chmod 600 "$HOME/.vnc/passwd"
    chmod 600 "$VNC_PASSWORD_FILE"
    log "VNC 随机密码已生成；使用 cat ~/.vnc/password.txt 查看（不会写入日志）"
  else
    rm -f "$HOME/.vnc/passwd.tmp"
    log "错误：VNC 密码生成失败，看 $LOG 上面的报错"
  fi
fi

if ! pgrep -x Xtigervnc >/dev/null 2>&1; then
  # 只在 X 没运行时清残留锁；运行中删锁会让新进程误判可抢占 :1
  rm -f /tmp/.X1-lock /tmp/.X11-unix/X1
  # -localhost yes：5901 只给本机 websockify 转发，不直接暴露
  Xtigervnc :1 -geometry 1280x800 -depth 24 -rfbport 5901 \
    -PasswordFile "$HOME/.vnc/passwd" -localhost yes \
    >"$HOME/.vnc/xtigervnc.log" 2>&1 &
fi

for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
  [ -e /tmp/.X11-unix/X1 ] && break
  sleep 1
done
[ -e /tmp/.X11-unix/X1 ] || log "错误：X 服务没起来，看 ~/.vnc/xtigervnc.log"

if ! pgrep -x fluxbox >/dev/null 2>&1; then
  DISPLAY=:1 fluxbox >"$HOME/.vnc/fluxbox.log" 2>&1 &
fi

# 桌面图标管理器：没有它 ~/Desktop 里的 .desktop 不会显示
if ! pgrep -f "pcmanfm --desktop" >/dev/null 2>&1; then
  DISPLAY=:1 pcmanfm --desktop >"$HOME/.vnc/pcmanfm.log" 2>&1 &
fi

if ! pgrep -f websockify >/dev/null 2>&1; then
  websockify --web=/usr/share/novnc 0.0.0.0:6080 localhost:5901 \
    >"$HOME/.vnc/websockify.log" 2>&1 &
fi

log "云桌面启动中：noVNC 6080，密码 vscode"
exec "$@"
