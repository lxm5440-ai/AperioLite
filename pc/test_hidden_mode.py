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
assert "def _stop_tray_icon()" in gui
assert "icon.visible = False" in gui
assert 'worker.join(timeout=2.0)' in gui
assert "root.withdraw()" in gui
assert "ap2_hotkey.GlobalHotkey" in gui
assert "彻底隐藏" in gui
assert '("后台", "隐藏模式 · 快捷键")' in gui
assert "恢复显示快捷键" in gui
assert "Ctrl + Alt + Shift + A" in gui
print("test_hidden_mode ok")
