#!/usr/bin/env bash
# 把 6080/8765 转发端口设为 Public（公开，手机不用登录 GitHub
# 就能连）。为什么要这个脚本：Codespaces 在重启/端口重新转发后
# 会把可见性重置为 Private，devcontainer.json 里写的
# "visibility": "public" 只在端口首次转发时生效，挡不住重置，
# 表现就是手机配对跳 GitHub 登录页。postStart 每次启动都跑这里
# 重新设一遍，监督进程还会定期复核。
#
# 失败不挡启动：没 gh / 不在 Codespaces / 令牌权限不够时只记日志
# 并打印手动办法，退出码仍为 0（postStart 不该因此报错）。
LOG_DIR="$HOME/.ap-pc"
mkdir -p "$LOG_DIR" 2>/dev/null || true
LOG="$LOG_DIR/ports.log"
log() { echo "[端口] $(date '+%F %T') $*" | tee -a "$LOG"; }

if [ -z "${CODESPACE_NAME:-}" ]; then
  log "不在 Codespaces 里（无 CODESPACE_NAME），跳过设公开"
  exit 0
fi
if ! command -v gh >/dev/null 2>&1; then
  log "缺 gh 命令，无法自动设公开。手动：Ports 页签右键 6080/8765 -> Port Visibility -> Public"
  exit 0
fi

# 分别设置并分别确认：gh CLI 对多个端口参数的处理在不同
# 版本间不一致；一个端口失败不能让另一个端口被误报为成功。
# 服务刚启动/转发未注册时可能 404，单端口各重试约 2 分钟。
failed=0
for port in 6080 8765; do
  ok=0
  for i in $(seq 1 24); do
    if gh codespace ports visibility "\${port}:public" \
         -c "$CODESPACE_NAME" >>"$LOG" 2>&1; then
      log "$port 已设为 Public（第 $i 次尝试）"
      ok=1
      break
    fi
    sleep 5
  done
  if [ "$ok" -ne 1 ]; then
    log "$port 自动设 Public 失败；检查 gh 登录权限与 Codespaces Ports 状态"
    failed=1
  fi
done
if [ "$failed" -ne 0 ]; then
  log "至少一个端口未能确认 Public；手动检查 Ports 页签 6080/8765 的可见性"
fi

exit 0
