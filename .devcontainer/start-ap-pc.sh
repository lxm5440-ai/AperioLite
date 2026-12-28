#!/usr/bin/env bash
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT/pc" || exit 1
export DISPLAY="${DISPLAY:-:1}"
if [ -f ap2_gui.py ]; then
  python3 ap2_gui.py
else
  python3 ap2_pc.py
fi
