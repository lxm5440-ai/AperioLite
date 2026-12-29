"""Reliable Windows desktop capture with independent backend fallback.

MSS is attempted first because it uses its own Win32 capture path instead of
Pillow ImageGrab. Pillow remains the compatibility fallback. A failed capture
raises; callers must not present a cached frame as live desktop content.
"""
from __future__ import annotations

import os
from typing import Tuple


def capture_desktop():
    # MSS uses its own Win32 capture path; Pillow ImageGrab is only the fallback.
    errors = []
    if os.name == "nt":
        try:
            import mss
            from PIL import Image
            with mss.mss() as capture:
                monitors = capture.monitors
                if not monitors:
                    raise RuntimeError("Windows 未检测到可采集的显示器")
                monitor = monitors[0]
                shot = capture.grab(monitor)
                if shot.width <= 0 or shot.height <= 0:
                    raise RuntimeError("MSS 返回了空桌面")
                return Image.frombytes("RGB", shot.size, shot.rgb), "mss"
        except Exception as exc:
            errors.append("MSS: " + str(exc)[:180])
    try:
        from PIL import ImageGrab
        image = ImageGrab.grab(all_screens=True).convert("RGB")
        if image.width <= 0 or image.height <= 0:
            raise RuntimeError("Pillow 返回了空桌面")
        return image, "pillow"
    except TypeError:
        try:
            image = ImageGrab.grab().convert("RGB")
            if image.width <= 0 or image.height <= 0:
                raise RuntimeError("Pillow 返回了空桌面")
            return image, "pillow"
        except Exception as exc:
            errors.append("Pillow: " + str(exc)[:180])
    except Exception as exc:
        errors.append("Pillow: " + str(exc)[:180])
    raise RuntimeError("；".join(errors) or "没有可用的桌面采集后端")
