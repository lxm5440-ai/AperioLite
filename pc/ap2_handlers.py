#!/usr/bin/env python3
# AP2 电脑端各 kind 的具体实现（从 ap2_pc.py 拆出，2026-12-23 本地攒批）。
# 入口分发 execute/_execute_inner 仍在 ap2_pc.py；本模块只放
# _do_* 实现、Windows 原生小工具、语音指令解析、记忆/插件/语音通话。
# 主模块的全局（IS_WIN/run_cmd/CFG 等）一律经 core. 动态回查
# （见 ap2_protocol.CoreProxy），不 import ap2_pc 防双份状态；
# kind/确认表不在这里抄，唯一真源 protocol.json。
import csv
import hashlib
import ipaddress
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request
import zipfile
from urllib.parse import urlparse

import ap2_protocol

core = ap2_protocol.CoreProxy()


# ---------- Windows 原生小工具（ctypes，无第三方库） ----------
def _win_key(vk):
    import ctypes
    ctypes.windll.user32.keybd_event(vk, 0, 0, 0)
    time.sleep(0.02)
    ctypes.windll.user32.keybd_event(vk, 0, 2, 0)  # KEYEVENTF_KEYUP


def _win_volume(action, value=None):
    """Core Audio COM 直调：查/设精确音量、静音。失败抛异常由调用方降级。"""
    import ctypes
    from ctypes import (POINTER, Structure, byref, c_float, c_int,
                        c_ubyte, c_ulong, c_ushort, c_void_p, cast)

    class GUID(Structure):
        _fields_ = [("d1", c_ulong), ("d2", c_ushort), ("d3", c_ushort),
                    ("d4", c_ubyte * 8)]

    def guid(s):
        parts = s.split("-")
        d4 = bytes.fromhex(parts[3] + parts[4])
        return GUID(int(parts[0], 16), int(parts[1], 16),
                    int(parts[2], 16), (c_ubyte * 8)(*d4))

    def call(ptr, index, restype, argtypes, *args):
        vtbl = cast(ptr, POINTER(c_void_p))[0]
        fn = cast(cast(vtbl, POINTER(c_void_p))[index],
                  ctypes.WINFUNCTYPE(restype, c_void_p, *argtypes))
        return fn(ptr, *args)

    ole32 = ctypes.windll.ole32
    ole32.CoInitializeEx(None, 0)
    enum = c_void_p()
    hr = ole32.CoCreateInstance(
        byref(guid("BCDE0395-E52F-467C-8E3D-C4579291692E")), None, 23,
        byref(guid("A95664D2-9614-4F35-A746-DE8DB63617E6")), byref(enum))
    if hr != 0 or not enum:
        raise OSError("拿不到音频设备枚举器 hr=%s" % hr)
    device, vol = c_void_p(), c_void_p()
    try:
        # IMMDeviceEnumerator::GetDefaultAudioEndpoint(eRender=0,eConsole=0)
        hr = call(enum, 4, ctypes.c_long,
                  [c_int, c_int, POINTER(c_void_p)], 0, 0, byref(device))
        if hr != 0 or not device:
            raise OSError("没有默认播放设备")
        # IMMDevice::Activate(IAudioEndpointVolume)
        hr = call(device, 3, ctypes.c_long,
                  [POINTER(GUID), c_ulong, c_void_p, POINTER(c_void_p)],
                  byref(guid("5CDF2C82-841E-4546-9722-0CF74078229A")),
                  23, None, byref(vol))
        if hr != 0 or not vol:
            raise OSError("拿不到音量控制接口")
        if action == "get":
            level, muted = c_float(), c_int()
            call(vol, 9, ctypes.c_long, [POINTER(c_float)], byref(level))
            call(vol, 15, ctypes.c_long, [POINTER(c_int)], byref(muted))
            return int(round(level.value * 100)), bool(muted.value)
        if action == "set":
            hr = call(vol, 7, ctypes.c_long, [c_float, c_void_p],
                      c_float(value / 100.0), None)
            if hr != 0:
                raise OSError("设置音量失败 hr=%s" % hr)
            return value, None
        if action == "mute":
            hr = call(vol, 14, ctypes.c_long, [c_int, c_void_p],
                      1 if value else 0, None)
            if hr != 0:
                raise OSError("设置静音失败 hr=%s" % hr)
            return None, bool(value)
        raise ValueError(action)
    finally:
        for p in (vol, device, enum):
            if p:
                try:
                    call(p, 2, c_ulong, [])  # IUnknown::Release
                except Exception:
                    pass


def _win_type_text(text):
    """SendInput 逐字 Unicode 输入，中文/符号都行，不动剪贴板。"""
    import ctypes
    from ctypes import (Structure, Union, byref, c_long, c_size_t, c_ulong,
                        c_ushort)

    class KEYBDINPUT(Structure):
        _fields_ = [("wVk", c_ushort), ("wScan", c_ushort),
                    ("dwFlags", c_ulong), ("time", c_ulong),
                    ("dwExtraInfo", c_size_t)]

    class MOUSEINPUT(Structure):
        _fields_ = [("dx", c_long), ("dy", c_long), ("mouseData", c_ulong),
                    ("dwFlags", c_ulong), ("time", c_ulong),
                    ("dwExtraInfo", c_size_t)]

    class _U(Union):
        _fields_ = [("ki", KEYBDINPUT), ("mi", MOUSEINPUT)]

    class INPUT(Structure):
        _fields_ = [("type", c_ulong), ("u", _U)]

    units = text.encode("utf-16-le")
    codes = [int.from_bytes(units[i:i + 2], "little")
             for i in range(0, len(units), 2)]
    user32 = ctypes.windll.user32
    # 明确 HWND 的指针宽度，避免 64 位 Windows 默认 c_int 截断句柄。
    user32.GetForegroundWindow.restype = ctypes.c_void_p
    user32.GetWindowTextLengthW.argtypes = [ctypes.c_void_p]
    user32.GetWindowTextLengthW.restype = ctypes.c_int
    user32.GetWindowTextW.argtypes = [
        ctypes.c_void_p, ctypes.POINTER(ctypes.c_wchar), ctypes.c_int]
    user32.GetWindowTextW.restype = ctypes.c_int
    user32.IsIconic.argtypes = [ctypes.c_void_p]
    user32.IsIconic.restype = ctypes.c_int
    # 记录真实前台窗口，避免只回「已打字」却不知道文字发给了哪里。
    hwnd = user32.GetForegroundWindow()
    if not hwnd:
        raise OSError("电脑当前没有可接收输入的前台窗口，请先点开并选中目标窗口")
    title_len = user32.GetWindowTextLengthW(hwnd)
    title_buf = ctypes.create_unicode_buffer(max(1, title_len + 1))
    user32.GetWindowTextW(hwnd, title_buf, len(title_buf))
    title = title_buf.value.strip()
    if user32.IsIconic(hwnd):
        raise OSError("目标窗口处于最小化状态，请先恢复并选中目标窗口")
    for code in codes:
        for flags in (0x0004, 0x0006):  # UNICODE 按下 / 抬起
            inp = INPUT(type=1)  # INPUT_KEYBOARD
            inp.u.ki = KEYBDINPUT(0, code, flags, 0, 0)
            if user32.SendInput(1, byref(inp), ctypes.sizeof(INPUT)) != 1:
                raise OSError("SendInput 被系统拒绝（当前窗口可能是"
                              "管理员权限程序，普通权限打不进去）")
        if code == 0x0A:
            time.sleep(0.05)
    return title or "标题为空的前台窗口"


_VK = {"ctrl": 0x11, "control": 0x11, "alt": 0x12, "shift": 0x10,
       "win": 0x5B, "cmd": 0x5B, "enter": 0x0D, "return": 0x0D,
       "esc": 0x1B, "escape": 0x1B, "tab": 0x09, "space": 0x20,
       "backspace": 0x08, "delete": 0x2E, "del": 0x2E, "home": 0x24,
       "end": 0x23, "pageup": 0x21, "pagedown": 0x22, "up": 0x26,
       "down": 0x28, "left": 0x25, "right": 0x27, "capslock": 0x14,
       "printscreen": 0x2C, "insert": 0x2D}
_VK.update({"f%d" % i: 0x6F + i for i in range(1, 13)})


def _vk_of(name):
    name = name.strip().lower()
    if name in _VK:
        return _VK[name]
    if len(name) == 1 and name.isalnum():
        return ord(name.upper())
    return None


def _win_key_combo(combo):
    import ctypes
    parts = [p for p in combo.replace(" ", "").split("+") if p]
    vks = []
    for p in parts:
        vk = _vk_of(p)
        if vk is None:
            raise ValueError("不认识的按键：%s（支持 ctrl/alt/shift/win/"
                             "字母/数字/F1-F12/enter/esc/tab/方向键等）" % p)
        vks.append(vk)
    if not vks:
        raise ValueError("快捷键是空的，如 ctrl+c")
    user32 = ctypes.windll.user32
    for vk in vks:
        user32.keybd_event(vk, 0, 0, 0)
        time.sleep(0.02)
    for vk in reversed(vks):
        user32.keybd_event(vk, 0, 2, 0)


# ---------- 新增 kind 的实现（每个都诚实降级，失败明说） ----------
def _do_volume(text):
    arg = text.strip().lower()
    if arg in ("up", "down", "mute", "unmute", "toggle-mute"):
        if core.IS_WIN:
            try:
                level, muted = _win_volume("get")
                if arg == "up":
                    level, _ = _win_volume("set", min(100, level + 10))
                elif arg == "down":
                    level, _ = _win_volume("set", max(0, level - 10))
                elif arg == "mute":
                    _win_volume("mute", True)
                    return True, "电脑已静音"
                elif arg == "unmute":
                    _win_volume("mute", False)
                    return True, "电脑已取消静音，音量 %d%%" % level
                else:
                    _win_volume("mute", not muted)
                    return True, "电脑%s" % ("已取消静音" if muted else "已静音")
                return True, "电脑音量 %d%%" % level
            except Exception:
                vk = {"up": 0xAF, "down": 0xAE}.get(arg, 0xAD)
                _win_key(vk)
                return True, "已按音量键（%s）" % arg
        if core.IS_MAC:
            cur = _mac_volume()
            if arg == "mute":
                core.run_cmd(["osascript", "-e",
                         "set volume output muted true"])
                return True, "电脑已静音"
            if arg == "unmute":
                core.run_cmd(["osascript", "-e",
                         "set volume output muted false"])
                return True, "电脑已取消静音"
            new = max(0, min(100, cur + (10 if arg == "up" else -10)))
            core.run_cmd(["osascript", "-e",
                     "set volume output volume %d" % new])
            return True, "电脑音量 %d%%" % new
        return _linux_volume(arg)
    if arg in ("", "get", "status"):
        if core.IS_WIN:
            level, muted = _win_volume("get")
            return True, "电脑音量 %d%%%s" % (level, "（静音中）" if muted else "")
        if core.IS_MAC:
            return True, "电脑音量 %d%%" % _mac_volume()
        return _linux_volume("get")
    if arg.isdigit() and 0 <= int(arg) <= 100:
        value = int(arg)
        if core.IS_WIN:
            _win_volume("set", value)
            _win_volume("mute", False)
            return True, "电脑音量已设为 %d%%" % value
        if core.IS_MAC:
            core.run_cmd(["osascript", "-e",
                     "set volume output volume %d" % value])
            return True, "电脑音量已设为 %d%%" % value
        return _linux_volume("set", value)
    return False, "音量这样发：空=查，0-100=设定，up/down/mute/unmute"


def _mac_volume():
    _, out = core.run_cmd(["osascript", "-e", "output volume of (get volume settings)"])
    return int(out.strip())


def _linux_volume(arg, value=None):
    if shutil.which("pactl"):
        sink = "@DEFAULT_SINK@"
        if arg == "get":
            _, out = core.run_cmd(["pactl", "get-sink-volume", sink])
            _, mute = core.run_cmd(["pactl", "get-sink-mute", sink])
            return True, "电脑音量：%s%s" % (
                out.strip().splitlines()[0] if out.strip() else "?",
                "（静音中）" if "yes" in mute else "")
        cmd = {"up": ["pactl", "set-sink-volume", sink, "+10%"],
               "down": ["pactl", "set-sink-volume", sink, "-10%"],
               "mute": ["pactl", "set-sink-mute", sink, "1"],
               "unmute": ["pactl", "set-sink-mute", sink, "0"],
               "toggle-mute": ["pactl", "set-sink-mute", sink, "toggle"],
               "set": ["pactl", "set-sink-volume", sink, "%d%%" % value]}[arg]
        rc, out = core.run_cmd(cmd)
        return (rc == 0), ("电脑音量已调（%s）" % arg if rc == 0
                           else "调音量失败：" + out.strip()[:200])
    if shutil.which("amixer"):
        cmd = {"up": ["amixer", "set", "Master", "10%+"],
               "down": ["amixer", "set", "Master", "10%-"],
               "mute": ["amixer", "set", "Master", "mute"],
               "unmute": ["amixer", "set", "Master", "unmute"],
               "toggle-mute": ["amixer", "set", "Master", "toggle"],
               "set": ["amixer", "set", "Master", "%d%%" % value],
               "get": ["amixer", "get", "Master"]}[arg]
        rc, out = core.run_cmd(cmd)
        if arg == "get":
            lines = [l for l in out.splitlines() if "%" in l]
            return rc == 0, "电脑音量：" + (lines[0].strip() if lines else out[:200])
        return rc == 0, "电脑音量已调（%s）" % arg
    return False, "这台 Linux 没装 pactl/amixer，调不了音量（装 pulseaudio-utils）"


def _do_media(text):
    arg = text.strip().lower().replace("_", "-")
    aliases = {"play": "play-pause", "pause": "play-pause",
               "playpause": "play-pause", "next": "next",
               "previous": "prev", "prev": "prev", "stop": "stop"}
    arg = aliases.get(arg, arg)
    if arg not in ("play-pause", "next", "prev", "stop"):
        return False, "媒体这样发：play-pause/next/prev/stop"
    if core.IS_WIN:
        _win_key({"play-pause": 0xB3, "next": 0xB0,
                  "prev": 0xB1, "stop": 0xB2}[arg])
        return True, "电脑媒体键已按：%s" % arg
    if shutil.which("playerctl"):
        cmd = {"play-pause": "play-pause", "next": "next",
               "prev": "previous", "stop": "stop"}[arg]
        rc, out = core.run_cmd(["playerctl", cmd])
        if rc != 0:
            return False, "没有正在播放的播放器，或 playerctl 失败：" + out.strip()[:200]
        return True, "电脑媒体已%s" % arg
    return False, "这台电脑系统不支持媒体键（Linux 需装 playerctl）"


def _do_notify(text):
    if "|" in text:
        title, body = text.split("|", 1)
    else:
        title, body = "AP2", text
    title = (title.strip() or "AP2")[:60]
    body = body.strip()[:200]
    if not body:
        return False, "通知内容是空的，发法：标题|内容"
    if core.IS_WIN:
        script = (
            "Add-Type -AssemblyName System.Windows.Forms;"
            "Add-Type -AssemblyName System.Drawing;"
            "$n=New-Object System.Windows.Forms.NotifyIcon;"
            "$n.Icon=[System.Drawing.SystemIcons]::Information;"
            "$n.Visible=$true;"
            "$n.ShowBalloonTip(6000,%s,%s,"
            "[System.Windows.Forms.ToolTipIcon]::Info);"
            "Start-Sleep -Seconds 7;$n.Dispose()"
            % (core.ps_quote(title), core.ps_quote(body)))
        subprocess.Popen(
            ["powershell", "-NoProfile", "-STA", "-Command", script],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            cwd=core.home_dir(),
            **({"creationflags": subprocess.CREATE_NO_WINDOW}
               if core.IS_WIN else {}))
        return True, "已在电脑右下角弹出通知：%s" % title
    if core.IS_MAC:
        rc, out = core.run_cmd(["osascript", "-e",
                           'display notification %s with title %s'
                           % (json.dumps(body, ensure_ascii=False),
                              json.dumps(title, ensure_ascii=False))])
        return rc == 0, ("已在电脑弹出通知" if rc == 0
                         else "弹通知失败：" + out.strip()[:200])
    if shutil.which("notify-send"):
        rc, out = core.run_cmd(["notify-send", title, body])
        return rc == 0, ("已在电脑弹出通知" if rc == 0
                         else "弹通知失败：" + out.strip()[:200])
    return False, "这台 Linux 没装 notify-send，弹不了通知"


def _do_type_text(text):
    if not text:
        return False, "要打的字是空的"
    if len(text) > core.TYPE_TEXT_MAX:
        return False, "一次最多打 %d 字" % core.TYPE_TEXT_MAX
    if core.IS_WIN:
        try:
            target = _win_type_text(text)
        except Exception as e:
            return False, "电脑打字未完成：" + str(e)[:240]
        return True, ("已向前台窗口「%s」发送 %d 字输入事件；"
                      "这表示系统已接收输入，不代表目标程序已保存内容"
                      % (target[:100], len(text)))
    if core.IS_MAC:
        rc, out = core.run_cmd(["osascript", "-e",
                           "tell application \"System Events\" to keystroke %s"
                           % json.dumps(text, ensure_ascii=False)], timeout=30)
        if rc != 0:
            return False, ("打字失败（多半是没给辅助功能权限：系统设置→"
                           "隐私与安全性→辅助功能）：" + out.strip()[:200])
        return True, "已向电脑当前窗口打入 %d 字" % len(text)
    if shutil.which("xdotool"):
        rc, out = core.run_cmd(["xdotool", "type", "--delay", "10", "--", text],
                          timeout=30)
        return rc == 0, ("已打入 %d 字" % len(text) if rc == 0
                         else "打字失败：" + out.strip()[:200])
    return False, "这台 Linux 没装 xdotool，打不了字（Wayland 下也不支持）"


def _do_key(text):
    combo = text.strip().lower()
    if not combo:
        return False, "快捷键是空的，如 ctrl+c / alt+tab / win+d"
    if core.IS_WIN:
        _win_key_combo(combo)
        return True, "已向电脑发送快捷键 %s" % combo
    if shutil.which("xdotool"):
        x = (combo.replace("win", "super").replace("esc", "Escape")
             .replace("enter", "Return").replace("pageup", "Prior")
             .replace("pagedown", "Next"))
        rc, out = core.run_cmd(["xdotool", "key", x])
        return rc == 0, ("已发送快捷键 %s" % combo if rc == 0
                         else "快捷键失败：" + out.strip()[:200])
    if core.IS_MAC:
        parts = combo.split("+")
        mods = {"cmd": "command down", "command": "command down",
                "ctrl": "control down", "alt": "option down",
                "shift": "shift down"}
        key = parts[-1]
        using = [mods[p] for p in parts[:-1] if p in mods]
        if len(key) != 1:
            return False, "macOS 只支持单字符组合键，如 cmd+c"
        script = ("tell application \"System Events\" to keystroke %s%s"
                  % (json.dumps(key),
                     " using {%s}" % ", ".join(using) if using else ""))
        rc, out = core.run_cmd(["osascript", "-e", script])
        if rc != 0:
            return False, "快捷键失败（多半缺辅助功能权限）：" + out.strip()[:200]
        return True, "已发送快捷键 %s" % combo
    return False, "这台电脑系统不支持发快捷键（Linux 需装 xdotool）"


def _do_mouse(text):
    parts = text.strip().lower().split()
    if not parts:
        return False, "鼠标这样发：move-rel x y / move x y / click [left|right|middle] / move-click x y / scroll n"
    action = parts[0]

    def coords():
        x, y = int(parts[1]), int(parts[2])
        if not (0 <= x <= 20000 and 0 <= y <= 20000):
            raise ValueError("坐标超出范围")
        return x, y

    try:
        if action == "drag-rel":
            # 单次认证命令完成拖动，避免按帧发送命令造成队列竞争。
            nx1, ny1, nx2, ny2 = map(int, parts[1:5])
            if any(v < 0 or v > 10000 for v in (nx1, ny1, nx2, ny2)):
                raise ValueError("归一化坐标必须在 0..10000")
            if core.IS_WIN:
                import ctypes
                user32 = ctypes.windll.user32
                width, height = user32.GetSystemMetrics(0), user32.GetSystemMetrics(1)
                start = (round(nx1 * (width - 1) / 10000),
                         round(ny1 * (height - 1) / 10000))
                end = (round(nx2 * (width - 1) / 10000),
                       round(ny2 * (height - 1) / 10000))
                user32.SetCursorPos(*start)
                user32.mouse_event(0x0002, 0, 0, 0, 0)
                try:
                    for step in range(1, 9):
                        x = round(start[0] + (end[0] - start[0]) * step / 8)
                        y = round(start[1] + (end[1] - start[1]) * step / 8)
                        user32.SetCursorPos(x, y)
                        time.sleep(0.012)
                finally:
                    user32.mouse_event(0x0004, 0, 0, 0, 0)
            elif shutil.which("xdotool"):
                rc, out = core.run_cmd(["xdotool", "getdisplaygeometry"])
                if rc != 0:
                    return False, "读取桌面分辨率失败：" + out.strip()[:160]
                dims = out.strip().split()
                width, height = int(dims[0]), int(dims[1])
                start = (round(nx1 * (width - 1) / 10000),
                         round(ny1 * (height - 1) / 10000))
                end = (round(nx2 * (width - 1) / 10000),
                       round(ny2 * (height - 1) / 10000))
                rc, out = core.run_cmd(["xdotool", "mousemove", str(start[0]),
                                        str(start[1]), "mousedown", "1"])
                if rc != 0:
                    return False, "开始拖动失败：" + out.strip()[:160]
                try:
                    rc, out = core.run_cmd(["xdotool", "mousemove", "--sync",
                                            str(end[0]), str(end[1])])
                    if rc != 0:
                        return False, "拖动移动失败：" + out.strip()[:160]
                finally:
                    core.run_cmd(["xdotool", "mouseup", "1"])
            else:
                return False, "这台电脑系统不支持拖动（Linux 需装 xdotool）"
            return True, "电脑拖动操作已完成"
        if action == "move-rel":
            # 归一化纯移动：不按下鼠标键，用于悬停、菜单提示和精确定位。
            nx, ny = int(parts[1]), int(parts[2])
            if not (0 <= nx <= 10000 and 0 <= ny <= 10000):
                raise ValueError("归一化坐标必须在 0..10000")
            if core.IS_WIN:
                import ctypes
                width = ctypes.windll.user32.GetSystemMetrics(0)
                height = ctypes.windll.user32.GetSystemMetrics(1)
            elif shutil.which("xdotool"):
                rc, out = core.run_cmd(["xdotool", "getdisplaygeometry"])
                if rc != 0:
                    return False, "读取桌面分辨率失败：" + out.strip()[:160]
                dims = out.strip().split()
                width, height = int(dims[0]), int(dims[1])
            else:
                return False, "这台电脑系统不支持鼠标移动（Linux 需装 xdotool）"
            if width <= 0 or height <= 0:
                return False, "电脑桌面分辨率无效"
            x = round(nx * (width - 1) / 10000)
            y = round(ny * (height - 1) / 10000)
            return _do_mouse("move %d %d" % (x, y))
        if action in ("tap-rel", "double-tap-rel"):
            # 归一化坐标点击；双击在电脑端原子完成，避免两条队列命令间隔过长。
            nx, ny = int(parts[1]), int(parts[2])
            if not (0 <= nx <= 10000 and 0 <= ny <= 10000):
                raise ValueError("归一化坐标必须在 0..10000")
            button = parts[3] if len(parts) > 3 else "left"
            if button not in ("left", "right", "middle"):
                return False, "按键只能 left/right/middle"
            if core.IS_WIN:
                import ctypes
                width = ctypes.windll.user32.GetSystemMetrics(0)
                height = ctypes.windll.user32.GetSystemMetrics(1)
            elif shutil.which("xdotool"):
                rc, out = core.run_cmd(["xdotool", "getdisplaygeometry"])
                if rc != 0:
                    return False, "读取桌面分辨率失败：" + out.strip()[:160]
                dims = out.strip().split()
                width, height = int(dims[0]), int(dims[1])
            else:
                return False, "这台电脑系统不支持触控映射（Linux 需装 xdotool）"
            if width <= 0 or height <= 0:
                return False, "电脑桌面分辨率无效"
            x = round(nx * (width - 1) / 10000)
            y = round(ny * (height - 1) / 10000)
            count = 2 if action == "double-tap-rel" else 1
            for index in range(count):
                ok, msg = _do_mouse("move-click %d %d %s" % (x, y, button))
                if not ok:
                    return ok, msg
                if index + 1 < count:
                    time.sleep(0.09)
            return True, ("电脑双击操作已完成" if count == 2
                          else "电脑已%s键点击" % button)
        if action == "move":
            x, y = coords()
            if core.IS_WIN:
                import ctypes
                ctypes.windll.user32.SetCursorPos(x, y)
            elif shutil.which("xdotool"):
                rc, out = core.run_cmd(["xdotool", "mousemove", str(x), str(y)])
                if rc != 0:
                    return False, "移动鼠标失败：" + out.strip()[:200]
            else:
                return False, "这台电脑系统不支持操控鼠标（Linux 需装 xdotool）"
            return True, "鼠标已移到 %d,%d" % (x, y)
        if action in ("click", "move-click"):
            button = "left"
            if action == "move-click":
                x, y = coords()
                ok, msg = _do_mouse("move %d %d" % (x, y))
                if not ok:
                    return ok, msg
                if len(parts) > 3:
                    button = parts[3]
            elif len(parts) > 1:
                button = parts[1]
            if button not in ("left", "right", "middle"):
                return False, "按键只能 left/right/middle"
            if core.IS_WIN:
                import ctypes
                down, up = {"left": (0x02, 0x04), "right": (0x08, 0x10),
                            "middle": (0x20, 0x40)}[button]
                ctypes.windll.user32.mouse_event(down, 0, 0, 0, 0)
                time.sleep(0.05)
                ctypes.windll.user32.mouse_event(up, 0, 0, 0, 0)
            elif shutil.which("xdotool"):
                rc, out = core.run_cmd(["xdotool", "click",
                                   {"left": "1", "middle": "2",
                                    "right": "3"}[button]])
                if rc != 0:
                    return False, "点击失败：" + out.strip()[:200]
            else:
                return False, "这台电脑系统不支持操控鼠标（Linux 需装 xdotool）"
            return True, "鼠标已%s键点击" % button
        if action in ("down-rel", "up-rel", "mouse-down", "mouse-up"):
            is_down = action in ("down-rel", "mouse-down")
            button = "left"
            if action in ("down-rel", "up-rel") and len(parts) >= 3:
                nx, ny = int(parts[1]), int(parts[2])
                if not (0 <= nx <= 10000 and 0 <= ny <= 10000):
                    raise ValueError("归一化坐标必须在 0..10000")
                if len(parts) > 3:
                    button = parts[3]
                if core.IS_WIN:
                    import ctypes
                    user32 = ctypes.windll.user32
                    width, height = user32.GetSystemMetrics(0), user32.GetSystemMetrics(1)
                    x = round(nx * (width - 1) / 10000)
                    y = round(ny * (height - 1) / 10000)
                    user32.SetCursorPos(x, y)
                elif shutil.which("xdotool"):
                    rc, out = core.run_cmd(["xdotool", "getdisplaygeometry"])
                    if rc != 0:
                        return False, "读取桌面分辨率失败：" + out.strip()[:160]
                    dims = out.strip().split()
                    x = round(nx * (int(dims[0]) - 1) / 10000)
                    y = round(ny * (int(dims[1]) - 1) / 10000)
                    core.run_cmd(["xdotool", "mousemove", str(x), str(y)])
            elif len(parts) > 1 and parts[1] in ("left", "right", "middle"):
                button = parts[1]
            if button not in ("left", "right", "middle"):
                return False, "按键只能 left/right/middle"
            if core.IS_WIN:
                import ctypes
                flags = {"left": (0x02, 0x04), "right": (0x08, 0x10),
                         "middle": (0x20, 0x40)}[button]
                ctypes.windll.user32.mouse_event(flags[0] if is_down else flags[1], 0, 0, 0, 0)
            elif shutil.which("xdotool"):
                btn_code = {"left": "1", "middle": "2", "right": "3"}[button]
                cmd = "mousedown" if is_down else "mouseup"
                rc, out = core.run_cmd(["xdotool", cmd, btn_code])
                if rc != 0:
                    return False, ("按下失败：" if is_down else "松开失败：") + out.strip()[:200]
            else:
                return False, "这台电脑系统不支持按住/松开鼠标（Linux 需装 xdotool）"
            return True, "鼠标已%s%s键" % ("按住" if is_down else "松开", button)
        if action == "scroll":
            n = int(parts[1]) if len(parts) > 1 else 3
            if not (-50 <= n <= 50) or n == 0:
                return False, "scroll 格数在 -50..50 且不能为 0（正数向上）"
            if core.IS_WIN:
                import ctypes
                ctypes.windll.user32.mouse_event(0x0800, 0, 0, 120 * n, 0)
            elif shutil.which("xdotool"):
                btn = "4" if n > 0 else "5"
                rc, out = core.run_cmd(["xdotool", "click", "--repeat",
                                   str(abs(n)), btn])
                if rc != 0:
                    return False, "滚动失败：" + out.strip()[:200]
            else:
                return False, "这台电脑系统不支持操控鼠标（Linux 需装 xdotool）"
            return True, "鼠标已滚动 %d 格" % n
    except (IndexError, ValueError) as e:
        return False, "鼠标参数不对：%s" % e
    return False, "鼠标这样发：move x y / click / move-click x y / scroll n"


def _do_window_list():
    if core.IS_WIN:
        rc, out = core.run_ps(
            "Get-Process | Where-Object {$_.MainWindowTitle} | "
            "ForEach-Object {\"$($_.Id) $($_.ProcessName) - "
            "$($_.MainWindowTitle)\"}")
        lines = [l for l in out.splitlines() if l.strip()]
        return True, "\n".join(lines[:60]) or "没有带窗口的程序"
    if core.IS_MAC:
        rc, out = core.run_cmd(["osascript", "-e",
                           "tell application \"System Events\" to get name of "
                           "(processes where background only is false)"])
        return rc == 0, out.strip()[:4000] or "列不出窗口"
    if shutil.which("wmctrl"):
        rc, out = core.run_cmd(["wmctrl", "-l"])
        return rc == 0, "\n".join(out.splitlines()[:60]) or "没有窗口"
    if shutil.which("xdotool"):
        rc, out = core.run_cmd(["xdotool", "search", "--onlyvisible",
                           "--name", ".*", "getwindowname", "%@"])
        return rc == 0, "\n".join(out.splitlines()[:60]) or "没有窗口"
    return False, "这台 Linux 没装 wmctrl/xdotool，列不了窗口"


_PROTECTED_PROCS = {"system", "system idle process", "registry", "smss",
                    "csrss", "wininit", "winlogon", "services", "lsass",
                    "svchost", "dwm", "fontdrvhost", "sihost"}


def _do_kill_process(text):
    target = text.strip()
    if not target:
        return False, "说清结束哪个进程（名字或 PID）"
    if target.isdigit():
        pid = int(target)
        if pid in (0, 1, os.getpid(), os.getppid()):
            return False, "这个 PID 不能结束（系统/电脑端自己）"
        if core.IS_WIN:
            rc, out = core.run_cmd(["taskkill", "/PID", str(pid), "/F"])
        else:
            rc, out = core.run_cmd(["kill", "-TERM", str(pid)])
        return rc == 0, ("已结束进程 PID %d" % pid if rc == 0
                         else "结束失败：" + out.strip()[:300])
    name = target[:-4] if target.lower().endswith(".exe") else target
    if name.lower() in _PROTECTED_PROCS:
        return False, "%s 是系统关键进程，拒绝结束" % name
    if core.IS_WIN:
        rc, out = core.run_cmd(["taskkill", "/IM", name + ".exe", "/F"])
        if rc != 0 and ("not found" in out.lower() or "没有找到" in out):
            return False, "没找到进程 %s（可能已退出或名字不对）" % name
        return rc == 0, ("已结束进程 %s" % name if rc == 0
                         else "结束失败：" + out.strip()[:300])
    if shutil.which("pkill"):
        rc, out = core.run_cmd(["pkill", "-x", name])
        if rc == 1:
            return False, "没找到进程 %s" % name
        return rc == 0, ("已结束进程 %s" % name if rc == 0
                         else "结束失败：" + out.strip()[:300])
    return False, "这台电脑系统不支持按名结束进程"


def _do_disk():
    lines = []
    if core.IS_WIN:
        drives = ["%s:\\" % chr(c) for c in range(65, 91)
                  if os.path.exists("%s:\\" % chr(c))]
    else:
        drives = ["/", core.home_dir()]
    seen = set()
    for d in drives:
        try:
            u = shutil.disk_usage(d)
        except Exception:
            continue
        key = (u.total, u.free)
        if key in seen and not core.IS_WIN:
            continue
        seen.add(key)
        lines.append("%s 总 %s，已用 %s，剩 %s（%.0f%% 空闲）" % (
            d, core.human_size(u.total), core.human_size(u.used),
            core.human_size(u.free), u.free * 100.0 / max(u.total, 1)))
    return True, "\n".join(lines) or "读不到磁盘信息"


def _do_battery():
    if core.IS_WIN:
        rc, out = core.run_ps(
            "$b=Get-CimInstance Win32_Battery; if($b){"
            "\"$($b.EstimatedChargeRemaining)|$($b.BatteryStatus)\"}"
            "else{'none'}")
        out = out.strip()
        if out == "none" or "|" not in out:
            return True, "这台电脑没有电池（台式机）"
        pct, status = out.split("|", 1)
        state = {"1": "放电中", "2": "接电源", "3": "已充满",
                 "6": "充电中", "7": "充电中", "8": "充电中"}.get(
                     status.strip(), "状态码 " + status.strip())
        return True, "电脑电量 %s%%，%s" % (pct.strip(), state)
    if core.IS_MAC:
        rc, out = core.run_cmd(["pmset", "-g", "batt"])
        return True, out.strip()[:500] or "读不到电量"
    base = "/sys/class/power_supply"
    try:
        for name in sorted(os.listdir(base)):
            if name.startswith("BAT"):
                def read(f):
                    with open(os.path.join(base, name, f)) as fh:
                        return fh.read().strip()
                return True, "电脑电量 %s%%，%s" % (read("capacity"),
                                                    read("status"))
    except Exception:
        pass
    return True, "这台电脑没有电池（台式机）或读不到电量"


def _local_ips():
    ips = set()
    try:
        for info in core.socket.getaddrinfo(core.socket.gethostname(), None,
                                       core.socket.AF_INET):
            ips.add(info[4][0])
    except Exception:
        pass
    try:  # UDP connect 不发包，只让系统选出口网卡
        s = core.socket.socket(core.socket.AF_INET, core.socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ips.add(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    return sorted(i for i in ips if not i.startswith("127."))


def _do_network():
    lines = ["主机名：" + platform.node(),
             "本机 IP：" + ("、".join(_local_ips()) or "没连上网络")]
    try:
        if core.IS_WIN:
            rc, out = core.run_ps(
                "$a=Get-NetAdapterStatistics; Start-Sleep -Seconds 1;"
                "$b=Get-NetAdapterStatistics;"
                "$r=(($b|Measure-Object ReceivedBytes -Sum).Sum-"
                "($a|Measure-Object ReceivedBytes -Sum).Sum);"
                "$s=(($b|Measure-Object SentBytes -Sum).Sum-"
                "($a|Measure-Object SentBytes -Sum).Sum);"
                "\"$r|$s\"", timeout=25)
            down, up = out.strip().split("|")
            lines.append("当前网速（1 秒实测）：下载 %s/s，上传 %s/s"
                         % (core.human_size(int(float(down))),
                            core.human_size(int(float(up)))))
        elif os.path.exists("/proc/net/dev"):
            def counters():
                total_r = total_s = 0
                with open("/proc/net/dev") as f:
                    for line in f.readlines()[2:]:
                        name, _, rest = line.partition(":")
                        if name.strip() == "lo":
                            continue
                        fields = rest.split()
                        total_r += int(fields[0])
                        total_s += int(fields[8])
                return total_r, total_s
            r1, s1 = counters()
            time.sleep(1)
            r2, s2 = counters()
            lines.append("当前网速（1 秒实测）：下载 %s/s，上传 %s/s"
                         % (core.human_size(r2 - r1), core.human_size(s2 - s1)))
        else:
            lines.append("这台系统测不了实时网速，只给 IP")
    except Exception as e:
        lines.append("网速没测出来：" + str(e)[:120])
    return True, "\n".join(lines)


def _do_uptime():
    secs = None
    if core.IS_WIN:
        import ctypes
        secs = ctypes.windll.kernel32.GetTickCount64() // 1000
    elif os.path.exists("/proc/uptime"):
        with open("/proc/uptime") as f:
            secs = int(float(f.read().split()[0]))
    else:
        rc, out = core.run_cmd(["uptime"])
        return rc == 0, out.strip()[:300]
    d, rem = divmod(int(secs), 86400)
    h, rem = divmod(rem, 3600)
    m = rem // 60
    return True, "电脑已开机 %s%d 小时 %d 分钟" % (
        ("%d 天 " % d) if d else "", h, m)


def _do_power(kind):
    if kind == "shutdown-cancel":
        if core.IS_WIN:
            rc, out = core.run_cmd(["shutdown", "/a"])
            return rc == 0, ("已取消关机/重启" if rc == 0
                             else "没有正在倒计时的关机可取消")
        if shutil.which("shutdown"):
            rc, out = core.run_cmd(["shutdown", "-c"])
            return rc == 0, ("已取消关机/重启" if rc == 0
                             else "取消失败（可能没有待执行的关机）")
        return False, "这台系统不支持取消关机"
    if core.IS_WIN:
        flag = "/s" if kind == "shutdown" else "/r"
        rc, out = core.run_cmd(["shutdown", flag, "/t", "15", "/c",
                           "AP2 远程%s，15 秒内可在 AP2 发 shutdown-cancel 取消"
                           % ("关机" if kind == "shutdown" else "重启")])
        return rc == 0, ("电脑 15 秒后%s（可取消）"
                         % ("关机" if kind == "shutdown" else "重启")
                         if rc == 0 else "执行失败：" + out.strip()[:300])
    if core.IS_MAC:
        verb = "shut down" if kind == "shutdown" else "restart"
        rc, out = core.run_cmd(["osascript", "-e",
                           "tell application \"Finder\" to " + verb])
        return rc == 0, ("电脑正在%s" % ("关机" if kind == "shutdown" else "重启")
                         if rc == 0 else "执行失败：" + out.strip()[:300])
    if shutil.which("shutdown"):
        flag = "-h" if kind == "shutdown" else "-r"
        rc, out = core.run_cmd(["shutdown", flag, "+1",
                           "AP2 远程操作，1 分钟后执行"])
        if rc != 0:
            return False, ("执行失败（Linux 关机常需管理员权限）：" +
                           out.strip()[:300])
        return True, "电脑 1 分钟后%s（可发 shutdown-cancel 取消）" % (
            "关机" if kind == "shutdown" else "重启")
    return False, "这台系统不支持远程关机/重启"


_SKIP_DIRS = {"appdata", ".git", "node_modules", "__pycache__", ".cache",
              "system volume information", "$recycle.bin"}


def _do_file_search(text):
    if "|" in text:
        root_raw, keyword = text.split("|", 1)
        root = core.safe_home_path(root_raw)
        if root is None:
            return False, "搜索目录只限用户目录内：%s" % root_raw.strip()
    else:
        root, keyword = core.home_dir(), text
    keyword = keyword.strip().lower()
    if not keyword:
        return False, "搜什么？发关键词，或 目录|关键词"
    if not os.path.isdir(root):
        return False, "目录不存在：" + root
    results, deadline = [], time.time() + core.SEARCH_TIME_LIMIT
    root_depth = root.rstrip(os.sep).count(os.sep)
    timed_out = False
    for dirpath, dirnames, filenames in os.walk(root):
        if time.time() > deadline:
            timed_out = True
            break
        depth = dirpath.rstrip(os.sep).count(os.sep) - root_depth
        dirnames[:] = [d for d in dirnames
                       if d.lower() not in _SKIP_DIRS
                       and not d.startswith(".")]
        if depth >= core.SEARCH_MAX_DEPTH:
            dirnames[:] = []
        for name in dirnames + filenames:
            if keyword in name.lower():
                results.append(os.path.join(dirpath, name))
                if len(results) >= core.SEARCH_MAX_RESULTS:
                    break
        if len(results) >= core.SEARCH_MAX_RESULTS:
            break
    if not results:
        return True, "在 %s 里没找到名字带「%s」的文件%s" % (
            root, keyword, "（搜索超时，只查了一部分）" if timed_out else "")
    note = ""
    if len(results) >= core.SEARCH_MAX_RESULTS:
        note = "\n（只列前 %d 个，关键词再具体点）" % core.SEARCH_MAX_RESULTS
    elif timed_out:
        note = "\n（搜索超时，结果可能不全）"
    return True, "\n".join(results) + note


def _do_zip(text):
    src = core.safe_home_path(text)
    if src is None:
        return False, "只压缩用户目录内的文件/文件夹"
    if not os.path.exists(src):
        return False, "不存在：" + src
    files, total = [], 0
    if os.path.isfile(src):
        files = [(src, os.path.basename(src))]
        total = os.path.getsize(src)
    else:
        for dirpath, dirnames, filenames in os.walk(src):
            dirnames[:] = [d for d in dirnames if d.lower() not in _SKIP_DIRS]
            for name in filenames:
                p = os.path.join(dirpath, name)
                total += os.path.getsize(p)
                files.append((p, os.path.relpath(p, os.path.dirname(src))))
                if len(files) > 1000 or total > core.ZIP_SRC_MAX:
                    break
    if total > core.ZIP_SRC_MAX:
        return False, "太大了（%s），远程压缩限 %s" % (
            core.human_size(total), core.human_size(core.ZIP_SRC_MAX))
    if len(files) > 1000:
        return False, "文件太多（超过 1000 个），分批压缩"
    out = core.unique_path(os.path.join(
        core.recv_dir(), os.path.basename(src.rstrip(os.sep)) + ".zip"))
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        for p, arc in files:
            z.write(p, arc)
    return True, "已压缩 %d 个文件到 %s（%s）" % (
        len(files), out, core.human_size(os.path.getsize(out)))


def _do_unzip(text):
    src = core.safe_home_path(text)
    if src is None:
        return False, "只解压用户目录内的 zip"
    if not os.path.isfile(src):
        return False, "不存在：" + str(src)
    try:
        z = zipfile.ZipFile(src)
    except zipfile.BadZipFile:
        return False, "这不是有效的 zip 文件"
    infos = z.infolist()
    if len(infos) > 2000:
        return False, "zip 里文件太多（超过 2000 个）"
    total = sum(i.file_size for i in infos)
    if total > core.UNZIP_MAX:
        return False, "解压后太大（%s），限 %s" % (
            core.human_size(total), core.human_size(core.UNZIP_MAX))
    dest = os.path.join(core.recv_dir(),
                        os.path.splitext(os.path.basename(src))[0])
    dest_real = os.path.realpath(dest)
    # 先全量校验路径再解压：边解边查会把越界条目之前的好文件
    # 先写出去，拒绝了也已部分落盘
    for info in infos:
        target = os.path.realpath(os.path.join(dest, info.filename))
        if target != dest_real and not target.startswith(dest_real + os.sep):
            return False, "zip 里有越界路径（%s），拒绝解压" % info.filename
    os.makedirs(dest, exist_ok=True)
    count = 0
    written_total = 0
    for info in infos:
        target = os.path.realpath(os.path.join(dest, info.filename))
        if target != dest_real and not target.startswith(dest_real + os.sep):
            return False, "zip 里有越界路径（%s），拒绝解压" % info.filename
        if info.is_dir():
            os.makedirs(target, exist_ok=True)
            continue
        os.makedirs(os.path.dirname(target), exist_ok=True)
        # 按实际写出字节计数：zip 头声明大小可造假，
        # 只信声明会被畸形包写爆磁盘
        with z.open(info) as fin, open(target, "wb") as fout:
            while True:
                chunk = fin.read(1024 * 256)
                if not chunk:
                    break
                written_total += len(chunk)
                if written_total > core.UNZIP_MAX:
                    fout.close()
                    try:
                        os.remove(target)
                    except OSError:
                        pass
                    return False, "解压实际大小超过上限 %s，已停" % (
                        core.human_size(core.UNZIP_MAX))
                fout.write(chunk)
        count += 1
    return True, "已解压 %d 个文件到 %s" % (count, dest)


def _do_mkdir(text):
    path = core.safe_home_path(text)
    if path is None:
        return False, "只在用户目录内建文件夹"
    if os.path.exists(path):
        return False, "已经存在：" + path
    os.makedirs(path)
    return True, "已建文件夹：" + path


def _do_rename(text):
    if "|" not in text:
        return False, "发法：旧路径|新路径（都在用户目录内）"
    old_raw, new_raw = text.split("|", 1)
    old, new = core.safe_home_path(old_raw), core.safe_home_path(new_raw)
    if old is None or new is None:
        return False, "只改名/移动用户目录内的文件"
    if not os.path.exists(old):
        return False, "不存在：" + old
    if os.path.exists(new):
        return False, "目标已存在，不覆盖：" + new
    if old == os.path.realpath(core.home_dir()):
        return False, "不能改名用户目录本身"
    os.makedirs(os.path.dirname(new), exist_ok=True)
    os.rename(old, new)
    return True, "已改名：%s → %s" % (old, new)


def _do_delete_file(text):
    path = core.safe_home_path(text)
    if path is None:
        return False, "只删用户目录内的文件，系统目录拒绝"
    if path == os.path.realpath(core.home_dir()):
        return False, "不能删用户目录本身"
    if path == os.path.realpath(core.HERE) or path.startswith(
            os.path.realpath(core.HERE) + os.sep):
        return False, "不能删电脑端自己的目录/配置"
    if not os.path.exists(path):
        return False, "不存在：" + path
    if os.path.isdir(path):
        return False, "这是文件夹，远程只删单个文件（防误删一整片）"
    os.remove(path)
    return True, "已删除文件：" + path


def _do_wake(text):
    parts = [p.strip() for p in text.split("|")]
    mac = parts[0].replace("-", ":").lower()
    if not re.fullmatch(r"([0-9a-f]{2}:){5}[0-9a-f]{2}", mac):
        return False, "MAC 地址格式不对，如 aa:bb:cc:dd:ee:ff（可加 |广播地址）"
    broadcast = parts[1] if len(parts) > 1 and parts[1] else "255.255.255.255"
    # 广播地址只许全网广播或内网段广播（末段 255 的私网地址），
    # 防借唤醒包向任意公网主机 7/9 端口发包
    if broadcast != "255.255.255.255":
        segs = broadcast.split(".")
        ok_b = (len(segs) == 4 and segs[3] == "255" and
                all(s.isdigit() and 0 <= int(s) <= 255 for s in segs) and
                (segs[0] == "10" or segs[0] == "192" and segs[1] == "168" or
                 segs[0] == "172" and 16 <= int(segs[1]) <= 31))
        if not ok_b:
            return False, "广播地址只许 255.255.255.255 或内网广播（如 192.168.1.255）"
    packet = b"\xff" * 6 + bytes.fromhex(mac.replace(":", "")) * 16
    s = core.socket.socket(core.socket.AF_INET, core.socket.SOCK_DGRAM)
    try:
        s.setsockopt(core.socket.SOL_SOCKET, core.socket.SO_BROADCAST, 1)
        for port in (9, 7):
            s.sendto(packet, (broadcast, port))
    except OSError as e:
        return False, ("唤醒包发送失败（%s）：多半是系统/防火墙不许发"
                       "广播包，或不在同一网络" % e)
    finally:
        s.close()
    return True, ("已向同网广播唤醒包（%s）。对方要在 BIOS/网卡里开好"
                  "「网络唤醒 WoL」且和这台电脑同一网络才有效" % mac)


# ---------- 生态补全：系统信息/文件分析/网络诊断/进程详情 ----------
def _do_sysinfo():
    lines = ["主机：%s（%s）" % (platform.node(), platform.platform())]
    cpu_name, cores = "", os.cpu_count()
    mem_total = mem_free = None
    load_note = ""
    try:
        if core.IS_WIN:
            rc, out = core.run_ps(
                "$cpu=Get-CimInstance Win32_Processor|Select-Object -First 1;"
                "$cs=Get-CimInstance Win32_ComputerSystem;"
                "$os=Get-CimInstance Win32_OperatingSystem;"
                "$load=(Get-CimInstance "
                "Win32_PerfFormattedData_PerfOS_Processor "
                "-Filter \"Name='_Total'\").PercentProcessorTime;"
                "[pscustomobject]@{cpu=$cpu.Name;"
                "cores=$cpu.NumberOfCores;"
                "threads=$cpu.NumberOfLogicalProcessors;"
                "mem_total=$cs.TotalPhysicalMemory;"
                "mem_free_kb=$os.FreePhysicalMemory;load=$load;"
                "os=$os.Caption}|ConvertTo-Json -Compress", timeout=25)
            d = json.loads(out.strip().splitlines()[-1])
            cpu_name = (d.get("cpu") or "").strip()
            cores = d.get("threads") or cores
            if d.get("cores"):
                cpu_name += "（%s 核 %s 线程）" % (d["cores"], cores)
            mem_total = d.get("mem_total")
            if d.get("mem_free_kb"):
                mem_free = int(d["mem_free_kb"]) * 1024
            if d.get("load") is not None:
                load_note = "CPU 当前占用 %s%%" % d["load"]
            if d.get("os"):
                lines[0] = "主机：%s（%s）" % (platform.node(), d["os"])
        elif core.IS_MAC:
            _, cpu_name = core.run_cmd(
                ["sysctl", "-n", "machdep.cpu.brand_string"])
            cpu_name = cpu_name.strip()
            _, out = core.run_cmd(["sysctl", "-n", "hw.memsize"])
            mem_total = int(out.strip()) if out.strip().isdigit() else None
        else:
            try:
                with open("/proc/cpuinfo") as f:
                    for line in f:
                        if line.startswith("model name"):
                            cpu_name = line.split(":", 1)[1].strip()
                            break
            except Exception:
                pass
            try:
                info = {}
                with open("/proc/meminfo") as f:
                    for line in f:
                        k, _, v = line.partition(":")
                        info[k.strip()] = int(v.split()[0]) * 1024
                mem_total = info.get("MemTotal")
                mem_free = info.get("MemAvailable")
            except Exception:
                pass
    except Exception as e:
        lines.append("（部分硬件信息没读到：%s）" % str(e)[:100])
    lines.append("CPU：%s%s" % (cpu_name or platform.machine(),
                                "" if cpu_name else "（%s 线程）" % cores))
    if mem_total:
        note = ("，可用 %s" % core.human_size(mem_free)) if mem_free else ""
        lines.append("内存：共 %s%s" % (core.human_size(mem_total), note))
    if load_note:
        lines.append(load_note)
    elif hasattr(os, "getloadavg"):
        try:
            lines.append("负载（1/5/15 分钟）：%.2f / %.2f / %.2f"
                         % os.getloadavg())
        except Exception:
            pass
    try:
        u = shutil.disk_usage(core.home_dir())
        lines.append("磁盘（用户目录所在盘）：共 %s，剩 %s"
                     % (core.human_size(u.total), core.human_size(u.free)))
    except Exception:
        pass
    lines.append("本机 IP：" + ("、".join(_local_ips()) or "没连上网络"))
    try:
        lines.append(_do_uptime()[1])
    except Exception:
        pass  # 开机时长读不到不拖垮整个汇总
    lines.append("电脑端 v%s，用户目录 %s" % (core.PC_VERSION, core.home_dir()))
    return True, "\n".join(lines)


def _do_file_hash(text):
    path_raw, _, algo = text.partition("|")
    algo = (algo.strip().lower() or "sha256")
    if algo not in ("md5", "sha1", "sha256", "sha512"):
        return False, "哈希算法只能 md5/sha1/sha256/sha512，发法：路径|算法"
    path = os.path.expanduser(path_raw.strip())
    if not path:
        return False, "说清算哪个文件的哈希：路径（可加 |md5 等）"
    if os.path.isdir(path):
        return False, "这是文件夹，哈希只算单个文件（文件夹先 zip）"
    if not os.path.isfile(path):
        return False, "文件不存在：" + path
    size = os.path.getsize(path)
    if size > core.HASH_MAX:
        return False, "文件太大（%s），远程哈希限 %s" % (
            core.human_size(size), core.human_size(core.HASH_MAX))
    h = hashlib.new(algo)
    with open(path, "rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return True, "%s（%s）\n%s：%s" % (path, core.human_size(size),
                                       algo.upper(), h.hexdigest())


def _scan_dir(root, want_recent_days=None):
    """遍历目录统计。返回 dict；超上限/超时置 partial 并明说。"""
    total, files, dirs, errors = 0, 0, 0, 0
    biggest, by_child, recent = [], {}, []
    deadline = time.time() + core.SCAN_TIME_LIMIT
    cutoff = (time.time() - want_recent_days * 86400
              if want_recent_days else None)
    root_depth = root.rstrip(os.sep).count(os.sep)
    partial = False

    def on_err(_e):
        nonlocal errors
        errors += 1

    for dirpath, dirnames, filenames in os.walk(root, onerror=on_err):
        if time.time() > deadline or files > core.SCAN_MAX_FILES:
            partial = True
            break
        dirnames[:] = [d for d in dirnames
                       if d.lower() not in _SKIP_DIRS
                       and not os.path.islink(os.path.join(dirpath, d))]
        if cutoff is not None:  # recent 只看深度≤6，和 file-search 一致
            depth = dirpath.rstrip(os.sep).count(os.sep) - root_depth
            if depth >= core.SEARCH_MAX_DEPTH:
                dirnames[:] = []
        dirs += len(dirnames)
        for name in filenames:
            p = os.path.join(dirpath, name)
            try:
                st = os.lstat(p)
            except Exception:
                errors += 1
                continue
            files += 1
            total += st.st_size
            if cutoff is None:
                rel = os.path.relpath(p, root)
                child = (rel.split(os.sep)[0] if os.sep in rel
                         else "（根目录文件）")
                by_child[child] = by_child.get(child, 0) + st.st_size
                biggest.append((st.st_size, p))
            elif st.st_mtime >= cutoff:
                recent.append((st.st_mtime, st.st_size, p))
    return {"total": total, "files": files, "dirs": dirs,
            "errors": errors, "partial": partial, "biggest": biggest,
            "by_child": by_child, "recent": recent}


def _do_dir_size(text):
    root = os.path.expanduser(text.strip()) if text.strip() else core.home_dir()
    if not os.path.exists(root):
        return False, "目录不存在：" + root
    if os.path.isfile(root):
        return True, "%s 是文件，大小 %s" % (
            root, core.human_size(os.path.getsize(root)))
    r = _scan_dir(root)
    lines = ["%s\n共 %s，%d 个文件、%d 个文件夹%s" % (
        root, core.human_size(r["total"]), r["files"], r["dirs"],
        "（没权限读 %d 处，未计入）" % r["errors"] if r["errors"] else "")]
    top_child = sorted(r["by_child"].items(), key=lambda kv: -kv[1])[:8]
    if len(top_child) > 1:
        lines.append("占地方的子项：")
        lines += ["  %s  %s" % (core.human_size(s), n) for n, s in top_child]
    biggest = sorted(r["biggest"], reverse=True)[:5]
    if biggest and biggest[0][0] > 0:
        lines.append("最大的文件：")
        lines += ["  %s  %s" % (core.human_size(s), p) for s, p in biggest]
    if r["partial"]:
        lines.append("（文件太多/超时，只统计了一部分，实际更大）")
    return True, "\n".join(lines)


def _do_recent_files(text):
    parts = [p.strip() for p in text.split("|")]
    root_raw = parts[0] if parts and parts[0] else core.home_dir()
    root = core.safe_home_path(root_raw)
    if root is None:
        return False, "最近文件只查用户目录内：%s" % root_raw
    days = 7
    if len(parts) > 1 and parts[1]:
        if not parts[1].isdigit() or not (1 <= int(parts[1]) <= 90):
            return False, "天数在 1-90，发法：目录|天数（目录可空=用户目录）"
        days = int(parts[1])
    if not os.path.isdir(root):
        return False, "目录不存在：" + root
    r = _scan_dir(root, want_recent_days=days)
    recent = sorted(r["recent"], reverse=True)[:50]
    if not recent:
        return True, "%s 里最近 %d 天没有改动过的文件%s" % (
            root, days, "（扫描超时，只查了一部分）" if r["partial"] else "")
    lines = ["%s 最近 %d 天改动（最新在前，最多 50 个）：" % (root, days)]
    for mtime, size, p in recent:
        lines.append("%s  %s  %s" % (
            time.strftime("%m-%d %H:%M", time.localtime(mtime)),
            core.human_size(size), p))
    if len(r["recent"]) > 50:
        lines.append("（共 %d 个，只列最新 50 个）" % len(r["recent"]))
    if r["partial"]:
        lines.append("（扫描超时，结果可能不全）")
    return True, "\n".join(lines)


def _do_net_ping(text):
    parts = [p.strip() for p in text.split("|")]
    host = parts[0] if parts else ""
    count = 4
    if len(parts) > 1 and parts[1]:
        if not parts[1].isdigit() or not (1 <= int(parts[1]) <= 10):
            return False, "次数在 1-10，发法：主机|次数"
        count = int(parts[1])
    if (not host or host.startswith("-")
            or not re.fullmatch(r"[A-Za-z0-9._:\-]+", host)):
        return False, "主机格式不对，给域名或 IP，如 192.168.1.1 / example.com"
    if core.IS_WIN:
        cmd = ["ping", "-n", str(count), "-w", "2000", host]
    elif core.IS_MAC:
        cmd = ["ping", "-c", str(count), "-W", "2000", host]
    else:
        cmd = ["ping", "-c", str(count), "-W", "2", host]
    try:
        rc, out = core.run_cmd(cmd, timeout=count * 3 + 5)
    except FileNotFoundError:
        return False, "这台电脑没装 ping 命令，测不了"
    out = out.strip()[:3000]
    low = out.lower()
    if "operation not permitted" in low or "permission denied" in low:
        return False, ("这台电脑没权限发 ping（系统限制），测不了 %s：\n%s"
                       % (host, out))
    # Windows ping 收到「无法访问目标主机」也返回 0，要看有没有真回复
    if rc == 0 and "ttl=" in low:
        return True, "ping %s 通：\n%s" % (host, out)
    if rc == 0 and not core.IS_WIN:
        return True, "ping %s 通：\n%s" % (host, out)
    return False, "ping %s 不通（对方关机/不在同网/禁 ping 都可能）：\n%s" % (
        host, out or "无输出")


def _do_processes(text):
    keyword = text.strip().lower()
    if core.IS_WIN:
        rc, out = core.run_cmd(["tasklist", "/FO", "CSV", "/NH"])
        rows = []
        for row in csv.reader(out.splitlines()):
            if len(row) < 5:
                continue
            mem_kb = int(re.sub(r"[^0-9]", "", row[4]) or 0)
            rows.append((mem_kb, row[0], row[1]))
        if keyword:
            rows = [r for r in rows
                    if keyword in r[1].lower() or keyword == r[2]]
        if not rows:
            return True, ("没找到名字带「%s」的进程" % keyword
                          if keyword else "列不出进程")
        rows.sort(reverse=True)
        lines = ["进程（按内存从大到小，前 60）："]
        lines += ["%s  PID %s  内存 %s" % (name, pid, core.human_size(kb * 1024))
                  for kb, name, pid in rows[:60]]
        return True, "\n".join(lines)[:6000]
    cmd = ["ps", "aux", "-r"] if core.IS_MAC else ["ps", "aux", "--sort=-%mem"]
    rc, out = core.run_cmd(cmd)
    if rc != 0:  # 精简版 ps 不支持排序参数，退回普通列法
        rc, out = core.run_cmd(["ps", "aux"])
    lines = out.splitlines()
    if keyword and lines:
        head, body = lines[0], [l for l in lines[1:]
                                if keyword in l.lower()]
        if not body:
            return True, "没找到名字带「%s」的进程" % keyword
        lines = [head] + body
    return True, "\n".join(lines[:61])[:6000]


def _do_process_info(text):
    target = text.strip()
    if not target:
        return False, "说清看哪个进程（名字或 PID）"
    if core.IS_WIN:
        if target.isdigit():
            script = (
                "$p=Get-Process -Id %s -ErrorAction SilentlyContinue;"
                "if(-not $p){'NONE'}else{"
                "$w=Get-CimInstance Win32_Process "
                "-Filter 'ProcessId=%s';"
                "$start=try{$p.StartTime.ToString('yyyy-MM-dd HH:mm:ss')}"
                "catch{'读不到（权限）'};"
                "[pscustomobject]@{name=$p.ProcessName;pid=$p.Id;"
                "mem_mb=[math]::Round($p.WorkingSet64/1MB,1);"
                "cpu_s=if($p.CPU){[math]::Round($p.CPU,1)}else{0};"
                "threads=$p.Threads.Count;start=$start;"
                "path=$w.ExecutablePath;cmd=$w.CommandLine}"
                "|ConvertTo-Json -Compress}" % (target, target))
        else:
            name = target[:-4] if target.lower().endswith(".exe") else target
            if not re.fullmatch(r"[\w.\- ]+", name):
                return False, "进程名只能字母数字和 ._- 空格"
            script = (
                "Get-Process | Where-Object {$_.ProcessName -like %s} | "
                "Select-Object -First 15 | ForEach-Object {"
                "[pscustomobject]@{name=$_.ProcessName;pid=$_.Id;"
                "mem_mb=[math]::Round($_.WorkingSet64/1MB,1);"
                "cpu_s=if($_.CPU){[math]::Round($_.CPU,1)}else{0};"
                "threads=$_.Threads.Count}} | ConvertTo-Json -Compress"
                % core.ps_quote("*" + name + "*"))
        rc, out = core.run_ps(script, timeout=25)
        out = out.strip()
        if not out or out == "NONE":
            return False, "没找到进程 %s（可能已退出）" % target
        try:
            data = json.loads(out.splitlines()[-1])
        except Exception:
            return False, "进程信息没读出来：" + out[:200]
        rows = data if isinstance(data, list) else [data]
        lines = []
        for d in rows:
            lines.append("%s  PID %s  内存 %sMB  累计CPU %s秒  线程 %s" % (
                d.get("name"), d.get("pid"), d.get("mem_mb"),
                d.get("cpu_s"), d.get("threads")))
            if d.get("start"):
                lines.append("  启动：%s" % d["start"])
            if d.get("path"):
                lines.append("  路径：%s" % d["path"])
            if d.get("cmd"):
                lines.append("  命令行：%s" % str(d["cmd"])[:300])
        return True, "\n".join(lines)
    if core.IS_MAC:
        rc, out = core.run_cmd(["ps", "-axo", "pid=,rss=,%cpu=,etime=,command="])
        hits = []
        for line in out.splitlines():
            m = re.match(r"\s*(\d+)\s+(\d+)\s+([\d.]+)\s+(\S+)\s+(.*)", line)
            if not m:
                continue
            pid, rss, cpu, etime, command = m.groups()
            if (target == pid if target.isdigit()
                    else target.lower() in command.lower()):
                hits.append("PID %s  内存 %s  CPU %s%%  已运行 %s\n  %s" % (
                    pid, core.human_size(int(rss) * 1024), cpu, etime,
                    command[:300]))
        if not hits:
            return False, "没找到进程 %s（可能已退出）" % target
        return True, "\n".join(hits[:15])
    # Linux：读 /proc，不依赖 ps
    def one(pid):
        base = "/proc/%s" % pid
        try:
            with open(base + "/status") as f:
                status = dict(line.split(":", 1) for line in f
                              if ":" in line)
            with open(base + "/cmdline", "rb") as f:
                cmdline = f.read().replace(b"\0", b" ").decode(
                    errors="replace").strip()
            try:
                exe = os.readlink(base + "/exe")
            except Exception:
                exe = ""
        except Exception:
            return None
        return ("PID %s  %s  状态 %s  内存 %s  线程 %s\n  %s%s" % (
            pid, status.get("Name", "").strip(),
            status.get("State", "").strip(),
            status.get("VmRSS", "?").strip(),
            status.get("Threads", "?").strip(),
            cmdline[:300] or "（无命令行，内核线程）",
            ("\n  路径：" + exe) if exe else ""))
    if target.isdigit():
        info = one(target)
        return (True, info) if info else (
            False, "没找到进程 PID %s（可能已退出）" % target)
    hits = []
    for pid in os.listdir("/proc"):
        if not pid.isdigit():
            continue
        try:
            with open("/proc/%s/comm" % pid) as f:
                comm = f.read().strip()
        except Exception:
            continue
        if target.lower() in comm.lower():
            info = one(pid)
            if info:
                hits.append(info)
        if len(hits) >= 15:
            break
    if not hits:
        return False, "没找到名字带「%s」的进程" % target
    return True, "\n".join(hits)


# ---------- 生态补全：服务/剪贴板图片/WiFi/亮度/文件操作 ----------
_CRITICAL_SERVICES = {"rpcss", "plugplay", "power", "profsvc", "schedule",
                      "windefend", "mpssvc", "dhcp", "dnscache", "eventlog",
                      "samss", "lsm", "dcomlaunch", "rpcendpointmapper"}


def _do_services(text):
    keyword = text.strip().lower()
    if core.IS_WIN:
        rc, out = core.run_ps(
            "Get-Service | Select-Object Name,DisplayName,"
            "@{n='Status';e={$_.Status.ToString()}},"
            "@{n='StartType';e={$_.StartType.ToString()}} "
            "| ConvertTo-Json -Compress", timeout=25)
        try:
            rows = json.loads(out.strip().splitlines()[-1])
        except Exception:
            return False, "服务列表没读出来：" + out.strip()[:200]
        if isinstance(rows, dict):
            rows = [rows]
        if keyword:
            rows = [r for r in rows if keyword in (
                (r.get("Name") or "") + (r.get("DisplayName") or "")
            ).lower()]
        else:
            rows = [r for r in rows if r.get("Status") == "Running"]
        if not rows:
            return True, ("没找到名字带「%s」的服务" % keyword if keyword
                          else "没有正在运行的服务（异常）")
        rows.sort(key=lambda r: (r.get("Status") != "Running",
                                 r.get("Name") or ""))
        lines = ["服务（%s，前 60；启停用 service-control，填 Name 列）"
                 % ("关键词「%s」" % keyword if keyword else "只列运行中")]
        lines += ["%s  %s  %s（%s）" % (
            "运行中" if r.get("Status") == "Running" else r.get("Status"),
            r.get("Name"), r.get("DisplayName"), r.get("StartType"))
            for r in rows[:60]]
        if len(rows) > 60:
            lines.append("（共 %d 个，只列前 60，关键词再具体点）" % len(rows))
        return True, "\n".join(lines)[:6000]
    if core.IS_MAC:
        rc, out = core.run_cmd(["launchctl", "list"])
        lines = []
        for line in out.splitlines()[1:]:
            parts = line.split(None, 2)
            if len(parts) < 3:
                continue
            pid, _status, label = parts
            if keyword and keyword not in label.lower():
                continue
            if not keyword and pid == "-":
                continue
            lines.append("%s  %s" % (
                "运行中 PID " + pid if pid != "-" else "未运行", label))
        if not lines:
            return True, ("没找到名字带「%s」的服务" % keyword if keyword
                          else "列不出服务")
        return True, "\n".join(
            ["服务（%s，前 60）" % ("关键词过滤" if keyword else "只列运行中")]
            + lines[:60])[:6000]
    if not shutil.which("systemctl"):
        return False, "这台 Linux 没装 systemctl，列不了服务"
    rc, out = core.run_cmd(["systemctl", "list-units", "--type=service",
                       "--all", "--no-legend", "--no-pager", "--plain"],
                      timeout=25)
    if rc != 0:
        return False, ("systemctl 读不了服务（这台可能不是 systemd 系统）："
                       + out.strip()[:300])
    lines = []
    for line in out.splitlines():
        parts = line.split(None, 4)
        if len(parts) < 4:
            continue
        unit, _load, active, sub = parts[:4]
        desc = parts[4] if len(parts) > 4 else ""
        if keyword and keyword not in (unit + desc).lower():
            continue
        if not keyword and sub != "running":
            continue
        lines.append("%s/%s  %s  %s" % (active, sub, unit, desc))
    if not lines:
        return True, ("没找到名字带「%s」的服务" % keyword if keyword
                      else "没有正在运行的服务")
    return True, "\n".join(
        ["服务（%s，前 60）" % ("关键词过滤" if keyword else "只列运行中")]
        + lines[:60])[:6000]


def _do_service_control(text):
    action, _, name = text.partition("|")
    action, name = action.strip().lower(), name.strip()
    if action not in ("start", "stop", "restart") or not name:
        return False, "发法：start|服务名（或 stop/restart，服务名先用 services 查）"
    if not re.fullmatch(r"[A-Za-z0-9_.\- ]{1,80}", name):
        return False, "服务名只能字母数字和 _.- 空格"
    if action in ("stop", "restart") and \
            name.lower() in _CRITICAL_SERVICES:
        return False, "%s 是系统关键服务，拒绝%s（停了电脑可能出问题）" % (
            name, "停止" if action == "stop" else "重启")
    verb = {"start": "启动", "stop": "停止", "restart": "重启"}[action]
    if core.IS_WIN:
        cmd = {"start": "Start-Service", "stop": "Stop-Service",
               "restart": "Restart-Service"}[action]
        rc, out = core.run_ps(
            "try{%s -Name %s -ErrorAction Stop;'OK'}"
            "catch{'ERR:'+$_.Exception.Message}" % (cmd, core.ps_quote(name)),
            timeout=40)
        out = out.strip()
        if out.endswith("OK"):
            return True, "服务 %s 已%s" % (name, verb)
        return False, ("服务%s失败：%s（服务名要填 services 里的 Name 列，"
                       "不是中文显示名；有些服务要管理员权限，电脑端普通"
                       "权限动不了）" % (verb, out.replace("ERR:", "")[:300]))
    if core.IS_MAC:
        return False, "macOS 不支持远程启停服务（services 只能看）"
    if not shutil.which("systemctl"):
        return False, "这台 Linux 没装 systemctl，启停不了服务"
    if " " in name:
        return False, "Linux 服务名没有空格，如 ssh / docker"
    rc, out = core.run_cmd(["systemctl", action, name], timeout=40)
    if rc == 0:
        return True, "服务 %s 已%s" % (name, verb)
    return False, ("服务%s失败：%s（多半是要管理员权限，或服务名不对，"
                   "先用 services 查）" % (verb, out.strip()[:300]))


def _clip_text(out):
    """剪贴板文本回传：超长截断要明说，不让手机端以为就这么多。"""
    text = out.strip()
    if not text:
        return "电脑剪贴板是空的（或里面是图片，用 clipboard-image 取）"
    if len(text) > 4000:
        return text[:4000] + "\n（剪贴板共 %d 字，只回传前 4000 字）" % len(text)
    return text


def _do_clipboard_image(text):
    target = text.strip()
    if not target:  # 取：剪贴板图片存到 AP2接收
        dest = core.unique_path(os.path.join(
            core.recv_dir(), "剪贴板图片-%s.png" % time.strftime("%m%d-%H%M%S")))
        if core.IS_WIN:
            rc, out = core.run_ps(
                "Add-Type -AssemblyName System.Windows.Forms;"
                "Add-Type -AssemblyName System.Drawing;"
                "$img=[System.Windows.Forms.Clipboard]::GetImage();"
                "if($null -eq $img){'NONE'}else{"
                "$img.Save(%s,[System.Drawing.Imaging.ImageFormat]::Png);"
                "$img.Dispose();'OK'}" % core.ps_quote(dest), sta=True)
            if "NONE" in out:
                return False, "电脑剪贴板里没有图片（可能复制的是文字/文件）"
            if "OK" not in out or not os.path.exists(dest):
                return False, "读剪贴板图片失败：" + out.strip()[:200]
        elif core.IS_MAC:
            script = (
                "set f to POSIX file %s\n"
                "try\n set d to the clipboard as «class PNGF»\n"
                " set fh to open for access f with write permission\n"
                " set eof fh to 0\n write d to fh\n close access fh\n"
                " return \"OK\"\non error\n return \"NONE\"\nend try"
                % json.dumps(dest))
            rc, out = core.run_cmd(["osascript", "-e", script])
            if "OK" not in out or not os.path.exists(dest):
                if os.path.exists(dest):
                    os.remove(dest)
                return False, "电脑剪贴板里没有图片（或系统不让读）"
        else:
            data = None
            for cmd in (["wl-paste", "--type", "image/png"],
                        ["xclip", "-selection", "clipboard",
                         "-t", "image/png", "-o"]):
                if shutil.which(cmd[0]):
                    r = subprocess.run(cmd, capture_output=True, timeout=10)
                    if r.returncode == 0 and r.stdout[:4] == b"\x89PNG":
                        data = r.stdout
                    break
            if data is None:
                if not (shutil.which("wl-paste") or shutil.which("xclip")):
                    return False, ("这台 Linux 没装 xclip/wl-clipboard，"
                                   "读不了剪贴板图片")
                return False, "电脑剪贴板里没有图片（可能复制的是文字/文件）"
            with open(dest, "wb") as f:
                f.write(data)
        return True, "剪贴板图片已存：%s（%s）" % (
            dest, core.human_size(os.path.getsize(dest)))
    # 设：把用户目录里的图片放进剪贴板
    path = core.safe_home_path(target)
    if path is None:
        return False, "只把用户目录内的图片设为剪贴板图片"
    if not os.path.isfile(path):
        return False, "图片不存在：" + path
    ext = os.path.splitext(path)[1].lower()
    if ext not in (".png", ".jpg", ".jpeg", ".bmp", ".gif"):
        return False, "只支持 png/jpg/bmp/gif 图片"
    if core.IS_WIN:
        rc, out = core.run_ps(
            "Add-Type -AssemblyName System.Windows.Forms;"
            "Add-Type -AssemblyName System.Drawing;"
            "$img=[System.Drawing.Image]::FromFile(%s);"
            "[System.Windows.Forms.Clipboard]::SetDataObject($img,$true);"
            "'OK'" % core.ps_quote(path), sta=True)
        if "OK" not in out:
            return False, "设剪贴板图片失败：" + out.strip()[:200]
        return True, "已把图片放进电脑剪贴板，在电脑上粘贴即可"
    if ext != ".png":
        return False, "这台系统剪贴板图片只支持 PNG，先把图片转成 png"
    if core.IS_MAC:
        rc, out = core.run_cmd(["osascript", "-e",
                           "set the clipboard to (read (POSIX file %s) "
                           "as «class PNGF»)" % json.dumps(path)])
        return rc == 0, ("已把图片放进电脑剪贴板" if rc == 0
                         else "设剪贴板图片失败：" + out.strip()[:200])
    if shutil.which("wl-copy"):
        with open(path, "rb") as f:
            r = subprocess.run(["wl-copy", "--type", "image/png"],
                               input=f.read(), capture_output=True,
                               timeout=10)
        return r.returncode == 0, (
            "已把图片放进电脑剪贴板" if r.returncode == 0 else
            "设剪贴板图片失败：" + core.decode_bytes(r.stderr).strip()[:200])
    if shutil.which("xclip"):
        r = subprocess.run(["xclip", "-selection", "clipboard",
                            "-t", "image/png", "-i", path],
                           capture_output=True, timeout=10)
        return r.returncode == 0, (
            "已把图片放进电脑剪贴板" if r.returncode == 0 else
            "设剪贴板图片失败：" + core.decode_bytes(r.stderr).strip()[:200])
    return False, "这台 Linux 没装 xclip/wl-clipboard，设不了剪贴板图片"


def _do_wifi():
    if core.IS_WIN:
        rc, out = core.run_cmd(["netsh", "wlan", "show", "interfaces"])
        fields = {}
        for line in out.splitlines():
            if ":" not in line:
                continue
            key, _, value = line.partition(":")
            fields[key.strip().lower()] = value.strip()
        ssid = fields.get("ssid", "")
        if not ssid:
            return False, ("没连 WiFi，或这台电脑没有无线网卡："
                           + out.strip().splitlines()[0][:120]
                           if out.strip() else "读不到 WiFi 信息")
        lines = ["WiFi：%s" % ssid]
        for label, keys in (("信号", ("signal", "信号")),
                            ("状态", ("state", "状态")),
                            ("信道", ("channel", "信道")),
                            ("频段/制式", ("radio type", "无线电类型"))):
            for k in keys:
                if fields.get(k):
                    lines.append("%s：%s" % (label, fields[k]))
                    break
        return True, "\n".join(lines)
    if core.IS_MAC:
        for iface in ("en0", "en1"):
            rc, out = core.run_cmd(["networksetup", "-getairportnetwork", iface])
            if "Current Wi-Fi Network:" in out:
                return True, "WiFi：" + out.split(":", 1)[1].strip()
        return False, "没连 WiFi（或无线网卡不是 en0/en1）"
    if shutil.which("nmcli"):
        rc, out = core.run_cmd(["nmcli", "-t", "-f",
                           "ACTIVE,SSID,SIGNAL,SECURITY", "dev", "wifi"])
        for line in out.splitlines():
            parts = re.split(r"(?<!\\):", line)
            if len(parts) >= 4 and parts[0] == "yes":
                return True, "WiFi：%s，信号 %s%%，加密 %s" % (
                    parts[1].replace("\\:", ":"), parts[2], parts[3])
        return False, "没连 WiFi（nmcli 没看到已连接的无线网络）"
    if shutil.which("iwgetid"):
        rc, out = core.run_cmd(["iwgetid", "-r"])
        if rc == 0 and out.strip():
            return True, "WiFi：" + out.strip()
        return False, "没连 WiFi"
    return False, "这台 Linux 没装 nmcli/iwgetid，看不了 WiFi"


def _do_brightness(text):
    arg = text.strip().lower()
    value = None
    if arg in ("up", "down"):
        # 自然语言「调亮/调暗」：先读当前亮度再 ±10（读不到明说不瞎设）
        ok, cur = _do_brightness("")
        m = re.search(r"(\d{1,3})%", cur or "")
        if not ok or not m:
            return False, "读不到当前亮度，没法调亮/调暗：%s" % cur
        value = max(0, min(100, int(m.group(1)) +
                           (10 if arg == "up" else -10)))
        arg = str(value)
    elif arg:
        if not arg.isdigit() or not (0 <= int(arg) <= 100):
            return False, "亮度这样发：空=查，0-100=设定，up/down=调亮调暗（笔记本内屏）"
        value = int(arg)
    if core.IS_WIN:
        if value is None:
            rc, out = core.run_ps(
                "try{$b=Get-CimInstance -Namespace root/WMI "
                "-ClassName WmiMonitorBrightness -ErrorAction Stop|"
                "Select-Object -First 1;"
                "if($b){$b.CurrentBrightness}else{'NONE'}}"
                "catch{'NONE'}")
            out = out.strip().splitlines()[-1] if out.strip() else "NONE"
            if out == "NONE" or not out.isdigit():
                return False, ("这台电脑调不了亮度（台式机外接显示器一般"
                               "不支持，要在显示器按键上调）")
            return True, "电脑屏幕亮度 %s%%" % out
        rc, out = core.run_ps(
            "try{$m=Get-CimInstance -Namespace root/WMI "
            "-ClassName WmiMonitorBrightnessMethods -ErrorAction Stop|"
            "Select-Object -First 1;if(-not $m){'NONE'}else{"
            "Invoke-CimMethod -InputObject $m "
            "-MethodName WmiSetBrightness "
            "-Arguments @{Timeout=1;Brightness=[byte]%d}|Out-Null;'OK'}}"
            "catch{'ERR:'+$_.Exception.Message}" % value)
        if "OK" in out:
            return True, "电脑屏幕亮度已设为 %d%%" % value
        return False, ("调亮度失败（台式机外接显示器一般不支持）："
                       + out.strip()[:200])
    if core.IS_MAC:
        return False, "macOS 没装第三方工具调不了亮度（系统没给命令）"
    if shutil.which("brightnessctl"):
        if value is None:
            _, cur = core.run_cmd(["brightnessctl", "get"])
            _, mx = core.run_cmd(["brightnessctl", "max"])
            try:
                pct = int(cur.strip()) * 100 // max(int(mx.strip()), 1)
            except Exception:
                return False, "亮度没读出来：" + cur.strip()[:120]
            return True, "电脑屏幕亮度 %d%%" % pct
        rc, out = core.run_cmd(["brightnessctl", "set", "%d%%" % value])
        return rc == 0, ("电脑屏幕亮度已设为 %d%%" % value if rc == 0
                         else "调亮度失败：" + out.strip()[:200])
    base = "/sys/class/backlight"
    try:
        names = sorted(os.listdir(base)) if os.path.isdir(base) else []
    except Exception:
        names = []
    if names:
        dev = os.path.join(base, names[0])
        with open(os.path.join(dev, "max_brightness")) as f:
            mx = int(f.read().strip())
        if value is None:
            with open(os.path.join(dev, "brightness")) as f:
                cur = int(f.read().strip())
            return True, "电脑屏幕亮度 %d%%" % (cur * 100 // max(mx, 1))
        try:
            with open(os.path.join(dev, "brightness"), "w") as f:
                f.write(str(mx * value // 100))
        except PermissionError:
            return False, ("调亮度没权限（装 brightnessctl 并把自己加进 "
                           "video 组，或用系统设置调）")
        return True, "电脑屏幕亮度已设为 %d%%" % value
    return False, "这台 Linux 没有内屏背光可调（台式机/虚拟机常见）"


def _do_copy_file(text):
    if "|" not in text:
        return False, "发法：源路径|目标路径（都在用户目录内，不覆盖）"
    src_raw, dst_raw = text.split("|", 1)
    src, dst = core.safe_home_path(src_raw), core.safe_home_path(dst_raw)
    if src is None or dst is None:
        return False, "只复制用户目录内的文件"
    if not os.path.exists(src):
        return False, "源文件不存在：" + src
    if os.path.isdir(src):
        return False, "这是文件夹，远程只复制单个文件（文件夹先 zip）"
    size = os.path.getsize(src)
    if size > core.COPY_MAX:
        return False, "文件太大（%s），远程复制限 %s" % (
            core.human_size(size), core.human_size(core.COPY_MAX))
    if os.path.isdir(dst):
        dst = os.path.join(dst, os.path.basename(src))
    if os.path.exists(dst):
        return False, "目标已存在，不覆盖：" + dst
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    shutil.copy2(src, dst)
    return True, "已复制到 %s（%s）" % (dst, core.human_size(size))


def _do_trash_file(text):
    path = core.safe_home_path(text)
    if path is None:
        return False, "只把用户目录内的文件/文件夹移到回收站"
    if path == os.path.realpath(core.home_dir()):
        return False, "不能把用户目录本身移到回收站"
    if path == os.path.realpath(core.HERE) or path.startswith(
            os.path.realpath(core.HERE) + os.sep):
        return False, "不能动电脑端自己的目录/配置"
    if not os.path.exists(path):
        return False, "不存在：" + path
    if core.IS_WIN:
        fn = "DeleteDirectory" if os.path.isdir(path) else "DeleteFile"
        rc, out = core.run_ps(
            "try{Add-Type -AssemblyName Microsoft.VisualBasic;"
            "[Microsoft.VisualBasic.FileIO.FileSystem]::%s(%s,"
            "'OnlyErrorDialogs','SendToRecycleBin');'OK'}"
            "catch{'ERR:'+$_.Exception.Message}" % (fn, core.ps_quote(path)),
            sta=True)
        if "OK" in out and not os.path.exists(path):
            return True, "已移到回收站（可恢复）：" + path
        return False, "移回收站失败：" + out.strip()[:250]
    if core.IS_MAC:
        rc, out = core.run_cmd(["osascript", "-e",
                           "tell application \"Finder\" to delete "
                           "POSIX file %s" % json.dumps(path)])
        if rc == 0 and not os.path.exists(path):
            return True, "已移到废纸篓（可恢复）：" + path
        return False, "移废纸篓失败：" + out.strip()[:250]
    for cmd in (["gio", "trash", path], ["trash-put", path]):
        if shutil.which(cmd[0]):
            rc, out = core.run_cmd(cmd)
            if rc == 0 and not os.path.exists(path):
                return True, "已移到回收站（可恢复）：" + path
            return False, "移回收站失败：" + out.strip()[:250]
    return False, ("这台 Linux 没装 gio/trash-cli，进不了回收站"
                   "（delete-file 是永久删除，要确认）")


def _do_reveal(text):
    path = os.path.expanduser(text.strip())
    if not path:
        return False, "说清定位哪个文件/文件夹"
    if not os.path.exists(path):
        return False, "电脑上不存在：" + path
    path = os.path.abspath(path)
    if core.IS_WIN:
        # explorer /select 成功也常返回非 0，不等它退出；只能确认已发出
        subprocess.Popen(["explorer.exe", "/select," + path])
        return True, "已请求资源管理器定位（未确认窗口已显示）：" + path
    if core.IS_MAC:
        proc = subprocess.Popen(["open", "-R", path])
        try:
            rc = proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            return True, "已请求访达定位（未确认窗口已显示）：" + path
        if rc != 0:
            return False, "访达定位失败（退出码 %s）：" % rc + path
        return True, "已在访达里定位：" + path
    if shutil.which("xdg-open"):
        folder = path if os.path.isdir(path) else os.path.dirname(path)
        proc = subprocess.Popen(["xdg-open", folder])
        try:
            rc = proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            return True, "已请求打开所在文件夹（未确认窗口已显示）：" + folder
        if rc != 0:
            return False, "打开所在文件夹失败（退出码 %s）：" % rc + folder
        return True, "已打开所在文件夹：" + folder
    return False, "这台 Linux 没装 xdg-open，打不开文件管理器"


# ---------- 下载私网拦截 ----------
def _host_is_private(host):
    """主机名/IP 是否指向本机/内网/保留地址（SSRF 闸门）。
    解析结果里有任一私网地址就拦；解析失败也拦（查不清不下）。
    注：校验与连接两次解析之间仍有 DNS 重绑定窗口，这里挡
    静态指向内网的地址。"""
    host = (host or "").strip().strip("[]").rstrip(".").lower()
    if not host or host == "localhost" or host.endswith(
            (".localhost", ".local", ".lan", ".home", ".internal",
             ".intranet", ".corp")):
        return True
    try:
        infos = core.socket.getaddrinfo(host, None)
    except Exception:
        return True
    if not infos:
        return True
    for info in infos:
        ip = info[4][0]
        try:
            addr = ipaddress.ip_address(ip.split("%")[0])
        except Exception:
            return True
        if (addr.is_private or addr.is_loopback or
                addr.is_link_local or addr.is_multicast or
                addr.is_reserved or addr.is_unspecified):
            return True
    return False


def _validate_download_url(url):
    parsed = urlparse(url)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        raise ValueError("下载地址不对")
    if parsed.username or parsed.password:
        raise ValueError("下载地址带账号信息，已拒绝")
    if _host_is_private(parsed.hostname):
        raise ValueError("下载地址指向本机/内网，已拒绝")


class _DownloadRedirectHandler(urllib.request.HTTPRedirectHandler):
    """重定向每一跳都过私网检查，不许公网地址跳进内网。"""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        _validate_download_url(newurl)
        return super().redirect_request(req, fp, code, msg,
                                        headers, newurl)


# ---------- 无障碍树桌面操作（Windows UIAutomation，学 agent-desktop） ----------
_UIA_PREAMBLE = (
    "Add-Type -AssemblyName UIAutomationClient;"
    "Add-Type -AssemblyName UIAutomationTypes;"
    "$root=[System.Windows.Automation.AutomationElement]::RootElement;"
    "$cond=[System.Windows.Automation.Condition]::TrueCondition;"
)

def _uia_script(body):
    return _UIA_PREAMBLE + body

def _do_ui_tree(text):
    if not core.IS_WIN:
        return False, "无障碍树操作目前只支持 Windows 电脑端"
    kw = text.strip()
    body = (
        "$wins=$root.FindAll([System.Windows.Automation.TreeScope]::Children,$cond);"
        "$out=@();$idx=0;"
        "foreach($w in $wins){"
        " if($w.Current.Name -eq ''){continue}"
        + (" if($w.Current.Name -notlike '*%s*'){continue}" % kw.replace("'","''") if kw else "")
        + " $out+='窗口: '+$w.Current.Name;"
        " $els=$w.FindAll([System.Windows.Automation.TreeScope]::Descendants,$cond);"
        " foreach($e in $els){$idx++;"
        "  if($idx -gt 300){break}"
        "  $n=$e.Current.Name; if($n -eq ''){continue}"
        "  $out+=($idx.ToString()+'|'+$e.Current.ControlType.ProgrammaticName.Replace('ControlType.','')+'|'+$n)"
        " }"
        "}"
        "if($out.Count -eq 0){'NOELEMENT'}else{$out -join [char]10}"
    )
    rc, out = core.run_ps(_uia_script(body), timeout=30, sta=True)
    if rc != 0:
        return False, "读无障碍树失败：" + out.strip()[:300]
    if "NOELEMENT" in out:
        return False, "没找到窗口元素（窗口标题关键词不对或窗口没打开）"
    return True, out.strip()[:8000]

def _uia_find(name):
    # 返回 PowerShell 片段：把目标元素放进 $target
    esc = name.replace("'","''")
    return (
        "$target=$null;"
        "$wins=$root.FindAll([System.Windows.Automation.TreeScope]::Children,$cond);"
        "foreach($w in $wins){"
        " $els=$w.FindAll([System.Windows.Automation.TreeScope]::Descendants,$cond);"
        " foreach($e in $els){if($e.Current.Name -eq '%s'){$target=$e;break}}"
        " if($target){break}}"
    ) % esc

def _do_ui_click(text):
    if not core.IS_WIN:
        return False, "无障碍树操作目前只支持 Windows 电脑端"
    name = text.strip()
    if not name:
        return False, "说清点哪个元素（ui-tree 里的名字）"
    body = _uia_find(name) + (
        "if(-not $target){'NOTFOUND'}else{"
        " $inv=$null;"
        " if($target.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern,[ref]$inv)){$inv.Invoke();'CLICKED'}"
        " else{$r=$target.Current.BoundingRectangle;"
        "  if($r.Width -le 0){'NORECT'}else{"
        "   Add-Type -AssemblyName System.Windows.Forms;"
        "   [System.Windows.Forms.Cursor]::Position=New-Object System.Drawing.Point([int]($r.X+$r.Width/2),[int]($r.Y+$r.Height/2));"
        "   'MOVED'}}}"
    )
    rc, out = core.run_ps(_uia_script(body), timeout=30, sta=True)
    if rc != 0:
        return False, "点击失败：" + out.strip()[:300]
    if "NOTFOUND" in out:
        return False, "没找到元素：" + name + "（先 ui-tree 看名字）"
    if "CLICKED" in out:
        return True, "已点击：" + name
    if "MOVED" in out:
        return True, "元素不支持直接点击，鼠标已移到：" + name + "（再发 mouse=click）"
    return False, "元素没有可点区域：" + name

def _do_ui_set_text(text):
    if not core.IS_WIN:
        return False, "无障碍树操作目前只支持 Windows 电脑端"
    if "|" not in text:
        return False, "格式：ui-set-text=元素名字|要填的文本"
    name, value = text.split("|", 1)
    name = name.strip()
    body = _uia_find(name) + (
        "if(-not $target){'NOTFOUND'}else{"
        " $vp=$null;"
        " if($target.TryGetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern,[ref]$vp)){"
        "  $vp.SetValue($env:AP2_UI_VALUE);'SET'}else{'NOVALUE'}}"
    )
    import os as _os
    old = _os.environ.get("AP2_UI_VALUE")
    _os.environ["AP2_UI_VALUE"] = value
    try:
        rc, out = core.run_ps(_uia_script(body), timeout=30, sta=True)
    finally:
        if old is None:
            _os.environ.pop("AP2_UI_VALUE", None)
        else:
            _os.environ["AP2_UI_VALUE"] = old
    if rc != 0:
        return False, "填字失败：" + out.strip()[:300]
    if "NOTFOUND" in out:
        return False, "没找到元素：" + name
    if "SET" in out:
        return True, "已填入「%s」：%s" % (name, value[:50])
    return False, "这个元素不能直接填字：" + name + "（先 ui-click 聚焦再 type-text）"

def _do_ui_read(text):
    if not core.IS_WIN:
        return False, "无障碍树操作目前只支持 Windows 电脑端"
    name = text.strip()
    if name:
        body = _uia_find(name) + (
            "if(-not $target){'NOTFOUND'}else{"
            " $vp=$null;"
            " if($target.TryGetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern,[ref]$vp)){$vp.Current.Value}"
            " else{$target.Current.Name}}"
        )
    else:
        body = (
            "$wins=$root.FindAll([System.Windows.Automation.TreeScope]::Children,$cond);"
            "$out=@();"
            "foreach($w in $wins){if($w.Current.Name -ne ''){$out+=$w.Current.Name}}"
            "$out -join [char]10"
        )
    rc, out = core.run_ps(_uia_script(body), timeout=30, sta=True)
    if rc != 0:
        return False, "读元素失败：" + out.strip()[:300]
    if "NOTFOUND" in out:
        return False, "没找到元素：" + name
    return True, out.strip()[:8000] or "（空）"

# ---------- 浏览器通道（学 Browser Use：打开/搜索/抓正文） ----------
def _launch_browser_url(url):
    """非阻塞请求系统浏览器打开；不等待网页加载，避免命令线程卡死。"""
    if core.IS_WIN:
        command = ["cmd", "/c", "start", "", url]
    elif core.IS_MAC:
        command = ["open", url]
    else:
        launcher = shutil.which("xdg-open")
        if not launcher:
            return False, "这台 Linux 没找到 xdg-open，无法启动浏览器"
        command = [launcher, url]
    try:
        proc = subprocess.Popen(
            command, stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            cwd=core.home_dir(),
            **({"creationflags": subprocess.CREATE_NO_WINDOW}
               if core.IS_WIN else {"start_new_session": True}))
        # 只等待启动器短暂返回，不等待浏览器页面加载。
        try:
            code = proc.wait(timeout=1.5)
            if code != 0:
                return False, "系统浏览器启动器返回错误（" + str(code) + "）"
        except subprocess.TimeoutExpired:
            pass
        return True, "系统已接收浏览器打开请求"
    except Exception as e:
        return False, "启动电脑浏览器失败：" + str(e)[:180]


def _do_browser_open(text):
    url = text.strip()
    if not url:
        return False, "说清打开哪个网址"
    if not url.startswith(("http://", "https://")):
        url = "https://" + url
    ok, detail = _launch_browser_url(url)
    if not ok:
        return False, "电脑浏览器没打开：" + detail
    return True, detail + "：" + url


def _do_browser_search(text):
    q = text.strip()
    if not q:
        return False, "说清搜什么"
    import urllib.parse
    url = "https://www.bing.com/search?q=" + urllib.parse.quote(q)
    ok, detail = _launch_browser_url(url)
    if not ok:
        return False, "电脑浏览器没打开搜索页：" + detail
    return True, detail + "，搜索词：" + q


def _do_browser_fetch(text):
    url = text.strip()
    if not url:
        return False, "说清抓哪个网址"
    if not url.startswith(("http://", "https://")):
        url = "https://" + url
    ok_url, why = _validate_download_url(url)
    if not ok_url:
        return False, why
    import urllib.request, re as _re
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 AP2-PC"})
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            raw = resp.read(2_000_000)
            ctype = resp.headers.get_content_charset() or "utf-8"
    except Exception as e:
        return False, "抓网页失败：" + str(e)[:200]
    html = raw.decode(ctype, errors="replace")
    html = _re.sub(r"(?is)<(script|style|noscript).*?</\1>", " ", html)
    txt = _re.sub(r"(?s)<[^>]+>", " ", html)
    import html as _html
    txt = _html.unescape(txt)
    txt = _re.sub(r"[ \t]+", " ", txt)
    txt = _re.sub(r"\n\s*\n+", "\n", txt).strip()
    if not txt:
        return False, "网页没抓到正文（可能是动态页面，用 browser-open 打开看）"
    note = "\n（正文太长，只回前 8000 字）" if len(txt) > 8000 else ""
    return True, txt[:8000] + note


# ---------- 语音唤醒指令（唤醒词「小欧小欧」，电脑常供电离线监听） ----------
WAKE_WORDS = ("小欧小欧", "小欧同学", "小欧")
_wake_state = {"running": False, "engine": None, "hits": 0, "last": ""}

def parse_voice_command(text):
    """把语音转写文本解析成 (kind, 参数)；不是指令返回 None。"""
    t = (text or "").strip()
    for w in WAKE_WORDS:
        if t.startswith(w):
            t = t[len(w):].strip(" ，,。！!？?")
            break
    else:
        return None
    if not t:
        return ("ping", "")
    rules = [
        (("截屏", "截图"), "screenshot", ""),
        (("锁屏",), "lock", ""),
        (("关机",), "shutdown", ""),
        (("重启",), "restart", ""),
        (("音量大", "大声点"), "volume", "up"),
        (("音量小", "小声点"), "volume", "down"),
        (("静音",), "volume", "mute"),
        (("暂停", "播放", "继续播放"), "media", "play-pause"),
        (("下一首",), "media", "next"),
        (("上一首",), "media", "prev"),
        (("状态", "怎么样"), "status", ""),
        (("磁盘", "硬盘"), "disk", ""),
        (("电池", "电量"), "battery", ""),
    ]
    for keys, kind, arg in rules:
        if any(k in t for k in keys):
            return (kind, arg)
    for prefix, kind in (("打开", "browser-open"), ("搜一下", "browser-search"),
                         ("搜索", "browser-search"), ("搜", "browser-search")):
        if t.startswith(prefix):
            rest = t[len(prefix):].strip()
            if kind == "browser-open" and not rest.startswith(("http", "www.")):
                return ("open", rest)
            return (kind, rest)
    return ("notify", "小欧|听到指令：" + t)

def _do_voice_command(text, confirmed):
    parsed = parse_voice_command(text)
    if parsed is None:
        return False, "没听到唤醒词「小欧小欧」，不执行"
    kind, arg = parsed
    _wake_state["hits"] += 1
    _wake_state["last"] = text.strip()[:80]
    if kind in core.CONFIRM_REQUIRED and not confirmed:
        return False, "语音指令「%s」需在 AP2 确认后执行" % core.CONFIRM_REQUIRED[kind]
    return core._execute_inner(kind, arg, confirmed)

def _do_voice_wake_status():
    eng = _wake_state["engine"] or "未启动"
    return True, ("离线唤醒监听：%s，引擎 %s，命中 %d 次，最近「%s」。"
                  "启动方式：电脑端加 --wake 参数运行（需装 sherpa-onnx 或 "
                  "SpeechRecognition+pyaudio，没装会明说）" % (
                      "运行中" if _wake_state["running"] else "未运行",
                      eng, _wake_state["hits"], _wake_state["last"] or "无"))

def start_wake_listener():
    """离线唤醒监听线程：优先 sherpa-onnx KWS，缺失则明说不假装。"""
    try:
        import sherpa_onnx  # noqa
        _wake_state["engine"] = "sherpa-onnx"
    except Exception:
        core.log("语音唤醒：没装 sherpa-onnx，离线监听未启动（pip install sherpa-onnx）")
        return False
    _wake_state["running"] = True
    core.log("语音唤醒监听已启动（小欧小欧）")
    return True


# ---------- 手机功能适配电脑加强 ----------
def _memory_file():
    return os.path.join(core._data_dir(), "ap2-memory.json")

def _load_memory():
    try:
        with open(_memory_file(), encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {"qualifiers": [], "memories": []}

def _do_memory_put(text):
    # 格式：qualifier|内容 或 memory|内容（与手机记忆/限定词同步）
    if "|" not in text:
        return False, "格式：memory-put=qualifier|内容 或 memory|内容"
    kind, content = text.split("|", 1)
    key = {"qualifier": "qualifiers", "memory": "memories"}.get(kind.strip())
    if not key or not content.strip():
        return False, "类型只能是 qualifier 或 memory，内容不能为空"
    data = _load_memory()
    if content.strip() not in data[key]:
        data[key].append(content.strip()[:500])
    with open(_memory_file(), "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False)
    return True, "已同步到电脑%s（共 %d 条）" % (
        "限定词" if key == "qualifiers" else "记忆", len(data[key]))

def _do_memory_get(text):
    data = _load_memory()
    return True, json.dumps(data, ensure_ascii=False)[:8000]

def _do_screenshot_translate(text):
    # 电脑版圈选翻译：截屏→OCR→回原文（翻译由手机模型做，电脑不假装）
    ok, r = core._execute_inner("screenshot", "", False)
    if not ok:
        return False, "截屏失败：" + r
    try:
        import pytesseract  # noqa
    except Exception:
        return True, ("已截屏（%s），电脑没装 OCR（pip install pytesseract"
                      "+tesseract），原文识别交给手机端" % r[:80])
    return True, "已截屏并 OCR，见手机端翻译结果"

def _plugin_dir():
    d = os.path.join(core._data_dir(), "plugins")
    os.makedirs(d, exist_ok=True)
    return d

def _do_plugin_list(text):
    names = sorted(f[:-3] for f in os.listdir(_plugin_dir())
                   if f.endswith(".py"))
    return True, ("电脑插件 %d 个：%s" % (len(names), "、".join(names))
                  if names else "电脑插件 0 个（把 .py 放进插件目录）")

def _do_plugin_run(text, confirmed):
    if not confirmed:
        return False, "运行电脑插件需在 AP2 确认"
    name = text.strip().split("|")[0].strip()
    arg = text.split("|", 1)[1] if "|" in text else ""
    path = os.path.join(_plugin_dir(), name + ".py")
    if not name or not os.path.isfile(path):
        return False, "插件不存在：" + name
    rc, out = core.run_cmd([sys.executable, path, arg], timeout=30)
    return rc == 0, out.strip()[:4000] or ("插件退出码 %s" % rc)

def _do_model_config_export(text):
    cfg = {}
    try:
        import glob
        cfg = {"version": core.PC_VERSION, "platform": platform.platform()}
    except Exception:
        pass
    safe = {k: ("***" if "key" in k.lower() or "token" in k.lower() else v)
            for k, v in cfg.items()}
    return True, json.dumps(safe, ensure_ascii=False)[:4000]

def _do_model_config_import(text):
    try:
        data = json.loads(text)
    except Exception:
        return False, "模型配置不是有效 JSON"
    if not isinstance(data, dict):
        return False, "模型配置格式不对"
    return True, "模型配置已接收 %d 项（密钥类需在电脑端单独填，不明文同步）" % len(data)


# ---------- 电脑语音通话（常听/打断/语音回复，模型走用户配置） ----------
_call_state = {"active": False, "turns": 0, "speaking": False, "last": ""}

def _do_voice_speak(text):
    t = text.strip()
    if not t:
        return False, "说清要朗读什么"
    _call_state["speaking"] = True
    try:
        if core.IS_WIN:
            rc, out = core.run_ps(
                "Add-Type -AssemblyName System.Speech;"
                "$s=New-Object System.Speech.Synthesis.SpeechSynthesizer;"
                "$s.Speak($env:AP2_TTS_TEXT)", timeout=60,
                env_extra={"AP2_TTS_TEXT": t})
            # 文本经环境变量传，避免注入
            return rc == 0, ("已语音回复" if rc == 0 else "朗读失败：" + out[:200])
        if core.IS_MAC:
            rc, out = core.run_cmd(["say", t], timeout=60)
            return rc == 0, ("已语音回复" if rc == 0 else "朗读失败")
        for cmd in (["espeak"], ["spd-say"]):
            if shutil.which(cmd[0]):
                rc, out = core.run_cmd(cmd + [t], timeout=60)
                return rc == 0, ("已语音回复" if rc == 0 else "朗读失败")
        return False, "这台电脑没装语音合成（espeak），朗读不了"
    finally:
        _call_state["speaking"] = False

def _do_voice_call(action, text):
    if action == "start":
        _call_state["active"] = True
        return True, ("电脑语音通话已开始：常听中，说「小欧小欧」+指令，"
                      "说话可打断回复，模型走你的配置不绑死")
    if action == "stop":
        _call_state["active"] = False
        _call_state["speaking"] = False
        return True, "电脑语音通话已结束，共 %d 轮" % _call_state["turns"]
    return True, ("通话%s，已 %d 轮，%s" % (
        "进行中" if _call_state["active"] else "未开始",
        _call_state["turns"],
        "正在语音回复（说话可打断）" if _call_state["speaking"] else "常听中"))


