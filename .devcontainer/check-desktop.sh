#!/usr/bin/env bash
for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
  if (echo > /dev/tcp/127.0.0.1/6080) 2>/dev/null; then
    echo "云桌面 6080 已起来"
    exit 0
  fi
  sleep 2
done
echo "云桌面 6080 未起来：终端看 ~/.vnc/ 下 xtigervnc/fluxbox/websockify 日志"
exit 0
