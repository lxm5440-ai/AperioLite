#!/usr/bin/env bash
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT/pc" || { echo "找不到 pc 目录"; read -r -p "按回车关闭"; exit 1; }
export DISPLAY="${DISPLAY:-:1}"
PY=/usr/bin/python3
$PY -c "import tkinter" 2>/dev/null || PY=python3
echo "使用 $PY 显示 $DISPLAY 启动 AP电脑端..."
$PY ap2_gui.py || $PY ap2_pc.py
echo "程序已退出，上面是报错信息"; read -r -p "按回车关闭" || true
