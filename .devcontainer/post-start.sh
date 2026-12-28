#!/usr/bin/env bash
# 每次云电脑启动（postStart）都跑：补桌面图标、拉起监督进程
# 保活电脑端、把端口重新设为 Public、最后报一次真实状态。
# 任何一步失败只记日志，不挡 Codespace 打开。
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
mkdir -p "$HOME/.ap-pc" || true
LOG="$HOME/.ap-pc/post-start.log"
log() { echo "[启动] $(date '+%F %T') $*" | tee -a "$LOG"; }

bash "$ROOT/.devcontainer/setup.sh" >>"$LOG" 2>&1 || log "setup.sh 失败，看 $LOG"

# 监督进程：setsid 脱离 postStart 会话，关终端/页面不跟着死；
# 它自己用 flock 防重复启动。
if [ -e "$HOME/.ap-pc/stop-supervisor" ]; then
  log "有 stop-supervisor 标记，不自动启动电脑端（删掉 ~/.ap-pc/stop-supervisor 恢复）"
else
  setsid nohup bash "$ROOT/.devcontainer/supervise-ap-pc.sh" \
    >>"$HOME/.ap-pc/supervisor.log" 2>&1 < /dev/null &
  log "监督进程已拉起（电脑端死了会自动重启）"
fi

# 端口设公开要等服务监听+转发注册，放后台重试，不卡启动
setsid nohup bash "$ROOT/.devcontainer/make-ports-public.sh" \
  >>"$HOME/.ap-pc/ports.log" 2>&1 < /dev/null &
log "6080/8765 设 Public 已在后台进行（结果看 ~/.ap-pc/ports.log）"

bash "$ROOT/.devcontainer/check-desktop.sh" || true
exit 0
