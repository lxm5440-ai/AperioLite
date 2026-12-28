#!/usr/bin/env bash
# 手动启动 AP 电脑端（桌面图标/终端都走这里）。
# 入口统一 ap2_pc.py：界面模式自动开 8765 手机遥控 + 生成配对码。
# 不要跑 ap2_gui.py，它没有 __main__ 入口、单独运行立刻退出。
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export DISPLAY="${DISPLAY:-:1}"
PY=/usr/bin/python3
command -v "$PY" >/dev/null 2>&1 || PY=python3
cd "$ROOT/pc" || { echo "找不到 pc 目录"; exit 1; }

port_up() {
  "$PY" -c "import socket,sys; s=socket.socket(); s.settimeout(2); sys.exit(0 if s.connect_ex(('127.0.0.1',8765))==0 else 1)" 2>/dev/null
}

if port_up; then
  echo "AP 电脑端已在运行（8765 监听中），不用重复开。"
  echo "配对码在电脑端界面「连接」页；状态看桌面「AP状态检查」。"
  # 交互终端里停一下让用户看清；非交互直接退出不卡住
  [ -t 0 ] && read -r -p "按回车关闭" || true
  exit 0
fi

# 桌面没起来时界面开不了：配置完整就走无界面遥控模式，
# 没配对过则明说先开云桌面配对，不假装启动成功。
if ! xdpyinfo >/dev/null 2>&1; then
  echo "桌面显示 $DISPLAY 没起来（云桌面可能还没启动完）。"
  if "$PY" - <<'PYEOF'
import json, os, sys
try:
    cfg = json.load(open("ap2_pc_config.json", encoding="utf-8"))
    ok = bool(cfg.get("secret")) and len(str(cfg.get("pair_code") or "")) >= 6
except Exception:
    ok = False
sys.exit(0 if ok else 1)
PYEOF
  then
    echo "已有配对配置，改用无界面遥控模式 ap2_pc.py --remote 启动…"
    exec "$PY" ap2_pc.py --remote
  fi
  echo "还没配对过：先等云桌面起来（6080），在桌面双击「AP电脑端」完成配对。"
  [ -t 0 ] && read -r -p "按回车关闭" || true
  exit 1
fi

echo "使用 $PY 显示 $DISPLAY 启动 AP 电脑端（ap2_pc.py）…"
exec "$PY" ap2_pc.py
