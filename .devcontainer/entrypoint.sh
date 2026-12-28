#!/usr/bin/env bash
# 云桌面启动：VNC(:1/5901) + fluxbox + noVNC(6080)，然后执行容器命令。
# 幂等：重复启动不重复拉服务。失败不挡容器起来，但必须留痕：
# 所有报错写进 ~/.vnc/entrypoint.log 并打到容器日志，不再吞错。
export DISPLAY="${DISPLAY:-:1}"
export HOME="${HOME:-/home/vscode}"
LOG="$HOME/.vnc/entrypoint.log"
mkdir -p "$HOME/.vnc" "$HOME/Desktop"
log() { echo "[云桌面] $*" | tee -a "$LOG"; }

# 命令缺失先报出来，方便定位（构建时已验，运行期再兜一层）
for c in vncpasswd Xtigervnc fluxbox websockify pgrep; do
  command -v "$c" >/dev/null 2>&1 || log "错误：缺命令 $c，桌面起不来"
done

# 密码文件不存在或为空（旧版漏装 vncpasswd 时生成过 0 字节）都重新生成
if [ ! -s "$HOME/.vnc/passwd" ]; then
  if printf 'vscode\n' | vncpasswd -f > "$HOME/.vnc/passwd.tmp" 2>>"$LOG" \
     && [ -s "$HOME/.vnc/passwd.tmp" ]; then
    mv "$HOME/.vnc/passwd.tmp" "$HOME/.vnc/passwd"
    chmod 600 "$HOME/.vnc/passwd"
    log "VNC 密码已生成"
  else
    rm -f "$HOME/.vnc/passwd.tmp"
    log "错误：VNC 密码生成失败，看 $LOG 上面的报错"
  fi
fi

# 清掉上次残留的锁，避免 Xtigervnc 因旧锁起不来
rm -f /tmp/.X1-lock /tmp/.X11-unix/X1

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
[ -e /tmp/.X11-unix/X1 ] || log "错误：X 服务没起来，看 ~/.vnc/xtigervnc.log"

if ! pgrep -x fluxbox >/dev/null 2>&1; then
  DISPLAY=:1 fluxbox >"$HOME/.vnc/fluxbox.log" 2>&1 &
fi

if ! pgrep -f websockify >/dev/null 2>&1; then
  websockify --web=/usr/share/novnc 6080 localhost:5901 \
    >"$HOME/.vnc/websockify.log" 2>&1 &
fi

log "云桌面启动中：noVNC 6080，密码 vscode"
exec "$@"
