"""Regression checks for the fully-hidden global hotkey."""
from pathlib import Path

root = Path(__file__).resolve().parent
hotkey = (root / "ap2_hotkey.py").read_text(encoding="utf-8")
gui = (root / "ap2_gui.py").read_text(encoding="utf-8")
assert "RegisterHotKey" in hotkey and "UnregisterHotKey" in hotkey
assert "MOD_CONTROL | MOD_ALT | MOD_SHIFT | MOD_NOREPEAT" in hotkey
assert "PostThreadMessageW" in hotkey
assert "Ctrl+Alt+Shift+A" in hotkey
assert "def hide_completely" in gui
assert "def toggle_hidden_mode" in gui
assert "tray[\"icon\"].stop()" in gui
assert "root.withdraw()" in gui
assert "ap2_hotkey.GlobalHotkey" in gui
assert "彻底隐藏" in gui
print("test_hidden_mode ok")
