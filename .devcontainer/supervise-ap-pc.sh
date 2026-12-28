#!/usr/bin/env bash
# AP 电脑端监督进程：保证 ap2_pc.py 一直活着，死了自动重启。
# 入口统一 ap2_pc.py（界面模式会自动开 8765 手机遥控并生成
# 16 位配对码）。不要直接跑 ap2_gui.py——它只是界面模块、
# 没有 __main__ 入口，单独运行会立刻以 0 退出、服务根本不起，
# 这是之前“点了图标没服务”的根因。
#
# 单实例：flock 锁文件，重复启动直接退出。
# 停用：touch ~/.ap-pc/stop-supervisor 后杀掉本进程；
#       或 pkill -f supervise-ap-pc.sh（电脑端子进程一并停）。
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
STATE="$HOME/.ap-pc"
mkdir -p "$STATE"
LOG="$STATE/supervisor.log"
export DISPLAY="${DISPLAY:-:1}"
PY=/usr/bin/python3
command -v "$PY" >/dev/null 2>&1 || PY=python3

exec 9>"$STATE/supervisor.lock"
if ! flock -n 9; then
  echo "监督进程已在运行，不重复启动" >>"$LOG"
  exit 0
fi
echo $$ > "$STATE/supervisor.pid"

log() { echo "[监督] $(date '+%F %T') $*" >>"$LOG"; }

port_up() {
  "$PY" -c "import socket,sys; s=socket.socket(); s.settimeout(2); sys.exit(0 if s.connect_ex(('127.0.0.1',8765))==0 else 1)" 2>/dev/null
}

child=""
cleanup() {
  log "监督进程收到停止信号，停电脑端"
  [ -n "$child" ] && kill "$child" 2>/dev/null
  exit 0
}
trap cleanup TERM INT

backoff=5
last_ports_check=0
log "监督进程启动，DISPLAY=$DISPLAY"
while true; do
  if [ -e "$STATE/stop-supervisor" ]; then
    log "发现 stop-supervisor 标记，监督进程退出（删掉该文件后重启云电脑恢复）"
    [ -n "$child" ] && kill "$child" 2>/dev/null
    exit 0
  fi

  # 每 10 分钟复核一次端口公开，防运行中被重置回 Private
  now=$(date +%s)
  if [ $((now - last_ports_check)) -ge 600 ]; then
    last_ports_check=$now
    bash "$ROOT/.devcontainer/make-ports-public.sh" >/dev/null 2>&1 &
  fi

  if port_up; then
    backoff=5
    sleep 15
    continue
  fi

  # 8765 没监听：子进程还活着说明它卡住/没开服务，等一轮再杀
  if [ -n "$child" ] && kill -0 "$child" 2>/dev/null; then
    sleep 20
    if port_up; then
      continue
    fi
    log "电脑端进程活着但 8765 一直没监听，重启它"
    kill "$child" 2>/dev/null
    sleep 3
    kill -9 "$child" 2>/dev/null
    child=""
  fi

  # 已有别的实例在跑（用户手动开的界面）时 8765 会通，上面已
  # continue；走到这里就是真没服务，拉起一个。
  log "8765 未监听，启动 ap2_pc.py"
  started=$(date +%s)
  ( cd "$ROOT/pc" && exec "$PY" ap2_pc.py ) >>"$STATE/ap2_pc.supervisor.log" 2>&1 &
  child=$!
  echo "$child" > "$STATE/ap2_pc.pid"

  # 等它起来或退出，最多等 60 秒
  for _ in $(seq 1 30); do
    port_up && break
    kill -0 "$child" 2>/dev/null || break
    sleep 2
  done

  if port_up; then
    log "电脑端已起来（8765 监听中，pid=$child）"
    backoff=5
    continue
  fi

  if ! kill -0 "$child" 2>/dev/null; then
    wait "$child" 2>/dev/null
    rc=$?
    lived=$(( $(date +%s) - started ))
    log "电脑端退出（退出码 $rc，活了 ${lived} 秒），${backoff} 秒后重启；报错看 $STATE/ap2_pc.supervisor.log"
    child=""
    [ "$lived" -ge 120 ] && backoff=5
    sleep "$backoff"
    backoff=$(( backoff * 2 ))
    [ "$backoff" -gt 60 ] && backoff=60
  fi
done
