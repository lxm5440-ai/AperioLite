"""Windows global hotkey for AP's fully-hidden mode.

Default: Ctrl+Alt+Shift+A. No third-party keyboard hook or admin privilege
is required. The hotkey remains registered while AP is hidden and is released
when the application exits.
"""
import ctypes
import ctypes.wintypes
import os
import threading

MOD_ALT = 0x0001
MOD_CONTROL = 0x0002
MOD_SHIFT = 0x0004
MOD_NOREPEAT = 0x4000
WM_HOTKEY = 0x0312
WM_QUIT = 0x0012
HOTKEY_ID = 0xA702
HOTKEY_VK = ord("A")


class GlobalHotkey:
    def __init__(self, callback):
        self.callback = callback
        self.thread = None
        self.thread_id = 0
        self.ready = threading.Event()
        self.registered = False
        self.error = ""

    def start(self):
        if os.name != "nt":
            self.error = "全局快捷键仅支持 Windows"
            return False
        if self.thread and self.thread.is_alive():
            return self.registered
        self.thread = threading.Thread(
            target=self._message_loop, name="ap-global-hotkey", daemon=True)
        self.thread.start()
        self.ready.wait(3.0)
        return self.registered

    def _message_loop(self):
        user32 = ctypes.windll.user32
        kernel32 = ctypes.windll.kernel32
        # Explicit Win32 signatures avoid ctypes' default integer conversion
        # for pointers and message parameters on 64-bit Windows.
        user32.PeekMessageW.argtypes = [
            ctypes.POINTER(ctypes.wintypes.MSG), ctypes.wintypes.HWND,
            ctypes.wintypes.UINT, ctypes.wintypes.UINT, ctypes.wintypes.UINT]
        user32.PeekMessageW.restype = ctypes.wintypes.BOOL
        user32.RegisterHotKey.argtypes = [
            ctypes.wintypes.HWND, ctypes.c_int,
            ctypes.wintypes.UINT, ctypes.wintypes.UINT]
        user32.RegisterHotKey.restype = ctypes.wintypes.BOOL
        user32.GetMessageW.argtypes = [
            ctypes.POINTER(ctypes.wintypes.MSG), ctypes.wintypes.HWND,
            ctypes.wintypes.UINT, ctypes.wintypes.UINT]
        user32.GetMessageW.restype = ctypes.c_int
        user32.UnregisterHotKey.argtypes = [ctypes.wintypes.HWND, ctypes.c_int]
        user32.UnregisterHotKey.restype = ctypes.wintypes.BOOL
        user32.PostThreadMessageW.argtypes = [
            ctypes.wintypes.DWORD, ctypes.wintypes.UINT,
            ctypes.wintypes.WPARAM, ctypes.wintypes.LPARAM]
        user32.PostThreadMessageW.restype = ctypes.wintypes.BOOL
        kernel32.GetCurrentThreadId.restype = ctypes.wintypes.DWORD
        self.thread_id = kernel32.GetCurrentThreadId()
        # Force creation of this thread's message queue before signalling ready.
        msg = ctypes.wintypes.MSG()
        user32.PeekMessageW(ctypes.byref(msg), None, 0, 0, 0)
        modifiers = MOD_CONTROL | MOD_ALT | MOD_SHIFT | MOD_NOREPEAT
        self.registered = bool(
            user32.RegisterHotKey(None, HOTKEY_ID, modifiers, HOTKEY_VK))
        if not self.registered:
            self.error = "快捷键 Ctrl+Alt+Shift+A 已被其他程序占用或注册失败"
        self.ready.set()
        if not self.registered:
            return
        try:
            while True:
                result = user32.GetMessageW(ctypes.byref(msg), None, 0, 0)
                if result <= 0:
                    break
                if msg.message == WM_HOTKEY and msg.wParam == HOTKEY_ID:
                    try:
                        self.callback()
                    except Exception:
                        pass
        finally:
            user32.UnregisterHotKey(None, HOTKEY_ID)
            self.registered = False

    def stop(self):
        if not self.thread or not self.thread.is_alive():
            return
        if self.thread_id:
            ctypes.windll.user32.PostThreadMessageW(
                self.thread_id, WM_QUIT, 0, 0)
        self.thread.join(timeout=1.0)
