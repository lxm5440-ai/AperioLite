#!/usr/bin/env bash
# 真实状态检查：逐项报进程/端口/配对/公开状态，不假报。
# 6080 与 8765 都通退出 0，否则退出 1（postStart 里用 || true
# 包住不挡启动；手动跑时看退出码和每一行）。
export DISPLAY="${DISPLAY:-:1}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ok=1

tcp_up() { (echo > "/dev/tcp/127.0.0.1/$1") 2>/dev/null; }
proc_up() { pgrep -x "$1" >/dev/null 2>&1; }

for name in Xtigervnc fluxbox pcmanfm; do
  if proc_up "$name"; then echo "✓ $name 运行中"; else echo "✗ $name 没运行"; fi
done

if xdpyinfo >/dev/null 2>&1; then
  echo "✓ 显示 $DISPLAY 可用"
else
  echo "✗ 显示 $DISPLAY 不可用（界面开不了，看 ~/.vnc/ 日志）"
fi

if tcp_up 6080; then
  echo "✓ 云桌面 6080 已监听"
else
  echo "✗ 云桌面 6080 未监听（看 ~/.vnc/websockify.log）"; ok=0
fi

if tcp_up 8765; then
  echo "✓ AP 电脑端 8765 已监听（手机可配对遥控）"
else
  echo "✗ AP 电脑端 8765 未监听（监督进程会拉起；报错看 ~/.ap-pc/ap2_pc.supervisor.log）"; ok=0
fi

if pgrep -f "supervise-ap-pc.sh" >/dev/null 2>&1; then
  echo "✓ 监督进程运行中（电脑端死了自动重启）"
else
  echo "✗ 监督进程没运行（电脑端死了不会自动恢复）"
fi

# 配对状态只报有/无，绝不打印配对码和密钥本身
if /usr/bin/python3 - "$ROOT/pc/ap2_pc_config.json" <<'PYEOF' 2>/dev/null
import json, sys
try:
    cfg = json.load(open(sys.argv[1], encoding="utf-8"))
    sys.exit(0 if len(str(cfg.get("pair_code") or "")) >= 6 else 1)
except Exception:
    sys.exit(1)
PYEOF
then
  echo "✓ 已生成配对码（在电脑端界面「连接」页看）"
else
  echo "✗ 还没生成配对码（先在桌面打开一次 AP 电脑端）"
fi

if [ -n "${CODESPACE_NAME:-}" ]; then
  domain="${GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN:-app.github.dev}"
  echo "云桌面地址：https://${CODESPACE_NAME}-6080.${domain}"
  echo "手机配对地址：https://${CODESPACE_NAME}-8765.${domain}"
  echo "云桌面密码：运行 cat ~/.vnc/password.txt 查看（请勿分享该文件）"
  if command -v gh >/dev/null 2>&1; then
    echo "端口可见性（应为 public）："
    gh codespace ports -c "$CODESPACE_NAME" 2>&1 | sed 's/^/  /' \
      || echo "  查不到（gh 未登录或令牌权限不够），去 Ports 页签看"
  fi
fi

[ "$ok" = 1 ] && echo "结论：云桌面和电脑端都起来了" || echo "结论：还没全起来，看上面 ✗ 的行"
[ "$ok" = 1 ]
