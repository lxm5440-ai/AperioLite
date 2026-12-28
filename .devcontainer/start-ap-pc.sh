#!/usr/bin/env bash
# 一键启动 AP 电脑端界面（在 Codespaces 终端里运行）
cd "$(dirname "$0")/../pc" || exit 1
export DISPLAY="${DISPLAY:-:1}"
python3 ap2_pc.py
