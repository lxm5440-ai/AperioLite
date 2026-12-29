# AP2 PC-to-PC & Mobile reusable real-time remote desktop module.
# Protocol (same LAN_PORT 8765, zero external server, HMAC-v1 pair-code auth):
#   GET  /screen/meta                  -> {"ok": true, "width": W, "height": H, ...}
#   GET  /screen/stream?fps=10&q=55&w=1280 -> multipart/x-mixed-replace; boundary=ap2frame
#   POST /input                        -> normalized mouse/key/text JSON event
# Both PC viewer and Android mobile client reuse the exact same endpoints & HMAC headers.
from __future__ import annotations

import json
import math
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Callable, Dict, Iterator, Optional, Tuple

import ap2_transport

BOUNDARY = "ap2frame"
MAX_STREAM_FPS = 24
MIN_STREAM_FPS = 1
DEFAULT_STREAM_FPS = 10
DEFAULT_STREAM_QUALITY = 55
DEFAULT_STREAM_WIDTH = 1280


def map_normalized_to_pixel(
    x_ratio: Any, y_ratio: Any, width: int, height: int
) -> Tuple[int, int]:
    """Map normalized [0.0, 1.0] coordinates to real desktop pixels safely."""
    if width <= 0 or height <= 0:
        raise ValueError("桌面分辨率无效")
    xr = float(x_ratio)
    yr = float(y_ratio)
    if not (math.isfinite(xr) and math.isfinite(yr)):
        raise ValueError("坐标必须是有限数值")
    xr = max(0.0, min(1.0, xr))
    yr = max(0.0, min(1.0, yr))
    px = int(round(xr * max(0, width - 1)))
    py = int(round(yr * max(0, height - 1)))
    return px, py


def format_input_command(
    event: Dict[str, Any], width: int, height: int
) -> Tuple[str, str]:
    """Translate a normalized remote input event into (kind, text) for ap2_pc.execute()."""
    if not isinstance(event, dict):
        raise ValueError("输入事件必须是 JSON 对象")
    etype = str(event.get("type") or "").strip().lower()
    if etype == "click":
        px, py = map_normalized_to_pixel(event.get("x"), event.get("y"), width, height)
        btn = str(event.get("button") or "left").strip().lower()
        if event.get("double"):
            return "mouse", f"double-click {px} {py}"
        if btn == "right":
            return "mouse", f"right-click {px} {py}"
        if btn == "middle":
            return "mouse", f"middle-click {px} {py}"
        return "mouse", f"click {px} {py}"
    if etype == "move":
        px, py = map_normalized_to_pixel(event.get("x"), event.get("y"), width, height)
        return "mouse", f"move {px} {py}"
    if etype == "drag":
        x1, y1 = map_normalized_to_pixel(event.get("x1"), event.get("y1"), width, height)
        x2, y2 = map_normalized_to_pixel(event.get("x2"), event.get("y2"), width, height)
        return "mouse", f"drag {x1} {y1} {x2} {y2}"
    if etype == "scroll":
        delta = int(round(float(event.get("delta", 0))))
        if "x" in event and "y" in event and event["x"] is not None and event["y"] is not None:
            px, py = map_normalized_to_pixel(event.get("x"), event.get("y"), width, height)
            return "mouse", f"scroll {delta} {px} {py}"
        return "mouse", f"scroll {delta}"
    if etype == "key":
        key = str(event.get("key") or "").strip()
        if not key or len(key) > 64:
            raise ValueError("按键名无效")
        return "key", key
    if etype == "text":
        text = str(event.get("text") or "")
        if not text or len(text) > 1000:
            raise ValueError("输入文本为空或过长")
        return "type-text", text
    raise ValueError(f"不支持的输入类型：{etype}")


def normalize_host_port(raw: str, default_port: int = 8765) -> Tuple[str, int]:
    s = (raw or "").strip()
    if s.startswith(("http://", "https://")):
        parsed = urllib.parse.urlparse(s)
        host = parsed.hostname or ""
        port = parsed.port or default_port
    elif ":" in s and not s.startswith("["):
        host, port_s = s.rsplit(":", 1)
        port = int(port_s.strip())
    else:
        host = s
        port = default_port
    if not host:
        raise ValueError("主机地址不能为空")
    if not (1 <= port <= 65535):
        raise ValueError("端口超出有效范围")
    return host.strip(), port


def parse_mjpeg_chunks(byte_iter: Iterator[bytes], boundary: str = BOUNDARY) -> Iterator[bytes]:
    """Incremental parser for multipart/x-mixed-replace JPEG frame streams."""
    marker = ("--" + boundary).encode("ascii")
    buf = b""
    for chunk in byte_iter:
        if not chunk:
            continue
        buf += chunk
        while True:
            start = buf.find(marker)
            if start < 0:
                if len(buf) > 4 * 1024 * 1024:
                    buf = buf[-1024:]
                break
            after = start + len(marker)
            # End marker --boundary--
            if buf[after:after + 2] == b"--":
                return
            header_end = buf.find(b"\r\n\r\n", after)
            if header_end < 0:
                break
            headers_raw = buf[after:header_end].decode("ascii", "ignore")
            content_len = None
            for line in headers_raw.splitlines():
                if line.lower().startswith("content-length:"):
                    try:
                        content_len = int(line.split(":", 1)[1].strip())
                    except ValueError:
                        content_len = None
            body_start = header_end + 4
            if content_len is not None:
                body_end = body_start + content_len
                if len(buf) < body_end:
                    break
                frame = buf[body_start:body_end]
                buf = buf[body_end:]
                if frame:
                    yield frame
            else:
                next_marker = buf.find(marker, body_start)
                if next_marker < 0:
                    break
                frame = buf[body_start:next_marker].rstrip(b"\r\n")
                buf = buf[next_marker:]
                if frame:
                    yield frame


class RemoteDesktopClient:
    """Reusable HMAC-v1 LAN remote desktop client (PC-to-PC & mobile reference)."""

    def __init__(self, host_port: str, pair_code: str, timeout: int = 10):
        self.host, self.port = normalize_host_port(host_port)
        self.pair_code = (pair_code or "").replace("-", "").replace(" ", "").strip()
        if not self.pair_code:
            raise ValueError("配对码不能为空")
        self.timeout = timeout
        self.base_url = f"http://{self.host}:{self.port}"

    def _headers(self, method: str, raw_path: str, body: bytes = b"") -> Dict[str, str]:
        return ap2_transport._lan_headers(self.pair_code, method, raw_path, body=body)

    def get_meta(self) -> Dict[str, Any]:
        raw_path = "/screen/meta"
        req = urllib.request.Request(
            self.base_url + raw_path,
            headers=self._headers("GET", raw_path),
            method="GET",
        )
        with urllib.request.urlopen(req, timeout=self.timeout) as resp:
            return json.loads(resp.read().decode("utf-8", "replace"))

    def grab_frame(self) -> bytes:
        raw_path = "/screen"
        req = urllib.request.Request(
            self.base_url + raw_path,
            headers=self._headers("GET", raw_path),
            method="GET",
        )
        with urllib.request.urlopen(req, timeout=self.timeout) as resp:
            return resp.read()

    def iter_stream_frames(
        self,
        fps: int = DEFAULT_STREAM_FPS,
        quality: int = DEFAULT_STREAM_QUALITY,
        max_width: int = DEFAULT_STREAM_WIDTH,
        stop_event: Optional[threading.Event] = None,
    ) -> Iterator[bytes]:
        fps_c = max(MIN_STREAM_FPS, min(MAX_STREAM_FPS, int(fps)))
        q_c = max(25, min(90, int(quality)))
        w_c = max(480, min(1920, int(max_width)))
        raw_path = f"/screen/stream?fps={fps_c}&q={q_c}&w={w_c}"
        req = urllib.request.Request(
            self.base_url + raw_path,
            headers=self._headers("GET", raw_path),
            method="GET",
        )
        with urllib.request.urlopen(req, timeout=max(15, self.timeout)) as resp:
            def _chunks() -> Iterator[bytes]:
                while not (stop_event and stop_event.is_set()):
                    data = resp.read(32768)
                    if not data:
                        break
                    yield data
            for frame in parse_mjpeg_chunks(_chunks()):
                if stop_event and stop_event.is_set():
                    break
                yield frame

    def send_input(self, event: Dict[str, Any]) -> Dict[str, Any]:
        raw_path = "/input"
        body = json.dumps(event, ensure_ascii=False).encode("utf-8")
        headers = self._headers("POST", raw_path, body=body)
        headers["Content-Type"] = "application/json; charset=utf-8"
        req = urllib.request.Request(
            self.base_url + raw_path,
            data=body,
            headers=headers,
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=self.timeout) as resp:
            return json.loads(resp.read().decode("utf-8", "replace"))


def open_remote_viewer(
    parent: Any,
    host_port: str,
    pair_code: str,
    on_error: Optional[Callable[[str], None]] = None,
) -> Any:
    """Open a Tkinter live remote desktop window that displays frames and sends
    normalized mouse/keyboard coordinates back to the controlled PC."""
    import tkinter as tk
    from io import BytesIO
    try:
        from PIL import Image, ImageTk
    except ImportError:
        msg = "控制端缺少 Pillow（pip install Pillow），无法实时显示桌面流"
        if on_error:
            on_error(msg)
        return None

    client = RemoteDesktopClient(host_port, pair_code)
    win = tk.Toplevel(parent)
    win.title(f"AP 远程桌面 · {client.host}:{client.port}")
    win.geometry("1040x640")
    win.configure(bg="#11131a")

    bar = tk.Frame(win, bg="#1b1f2e", height=38)
    bar.pack(fill="x")
    status_var = tk.StringVar(value=f"正在连接 {client.host}:{client.port} …")
    tk.Label(bar, textvariable=status_var, fg="#d5dcff", bg="#1b1f2e",
             font=("Microsoft YaHei UI", 9)).pack(side="left", padx=12, pady=8)

    text_var = tk.StringVar()
    tk.Entry(bar, textvariable=text_var, width=26, bg="#252a3d", fg="#ffffff",
             insertbackground="#ffffff", relief="flat").pack(side="right", padx=(4, 10), pady=6)

    stop_event = threading.Event()
    img_state: Dict[str, Any] = {"photo": None, "draw_box": (0, 0, 1, 1), "fps": 0}

    def send_async(event: Dict[str, Any]) -> None:
        def _run() -> None:
            try:
                client.send_input(event)
            except Exception as exc:
                win.after(0, lambda: status_var.set(f"操作发送失败：{exc}"))
        threading.Thread(target=_run, daemon=True).start()

    def send_typed_text() -> None:
        t = text_var.get()
        if not t:
            return
        text_var.set("")
        send_async({"type": "text", "text": t})

    tk.Button(bar, text="发送文字", command=send_typed_text, bg="#4f6ef7",
              fg="#ffffff", relief="flat", padx=8).pack(side="right", pady=6)

    canvas = tk.Canvas(win, bg="#0d0f15", highlightthickness=0, cursor="crosshair")
    canvas.pack(fill="both", expand=True)

    def _ratio_from_event(ev: Any) -> Optional[Tuple[float, float]]:
        ox, oy, dw, dh = img_state["draw_box"]
        if dw <= 1 or dh <= 1:
            return None
        xr = (ev.x - ox) / float(dw)
        yr = (ev.y - oy) / float(dh)
        if xr < 0.0 or xr > 1.0 or yr < 0.0 or yr > 1.0:
            return None
        return round(xr, 5), round(yr, 5)

    def on_left_click(ev: Any) -> None:
        canvas.focus_set()
        pos = _ratio_from_event(ev)
        if pos:
            send_async({"type": "click", "x": pos[0], "y": pos[1], "button": "left"})

    def on_double_click(ev: Any) -> None:
        pos = _ratio_from_event(ev)
        if pos:
            send_async({"type": "click", "x": pos[0], "y": pos[1], "button": "left", "double": True})

    def on_right_click(ev: Any) -> None:
        pos = _ratio_from_event(ev)
        if pos:
            send_async({"type": "click", "x": pos[0], "y": pos[1], "button": "right"})

    def on_wheel(ev: Any) -> None:
        pos = _ratio_from_event(ev)
        delta = 3 if getattr(ev, "delta", 0) > 0 else -3
        payload: Dict[str, Any] = {"type": "scroll", "delta": delta}
        if pos:
            payload["x"], payload["y"] = pos
        send_async(payload)

    def on_key(ev: Any) -> None:
        key_map = {
            "Return": "enter", "BackSpace": "backspace", "Tab": "tab",
            "Escape": "esc", "Up": "up", "Down": "down", "Left": "left", "Right": "right",
            "Delete": "delete", "space": "space",
        }
        mapped = key_map.get(ev.keysym)
        if mapped:
            send_async({"type": "key", "key": mapped})
        elif ev.char and len(ev.char) == 1 and ord(ev.char) >= 32:
            send_async({"type": "text", "text": ev.char})

    canvas.bind("<Button-1>", on_left_click)
    canvas.bind("<Double-Button-1>", on_double_click)
    canvas.bind("<Button-3>", on_right_click)
    canvas.bind("<MouseWheel>", on_wheel)
    canvas.bind("<Key>", on_key)

    def render_frame(jpeg_bytes: bytes) -> None:
        if stop_event.is_set():
            return
        try:
            pil_img = Image.open(BytesIO(jpeg_bytes)).convert("RGB")
            cw = max(320, canvas.winfo_width())
            ch = max(200, canvas.winfo_height())
            pil_img.thumbnail((cw, ch))
            dw, dh = pil_img.size
            ox = (cw - dw) // 2
            oy = (ch - dh) // 2
            photo = ImageTk.PhotoImage(pil_img)
            img_state["photo"] = photo
            img_state["draw_box"] = (ox, oy, dw, dh)
            canvas.delete("all")
            canvas.create_image(ox, oy, anchor="nw", image=photo)
        except Exception:
            pass

    def stream_worker() -> None:
        frames = 0
        t0 = time.time()
        try:
            meta = client.get_meta()
            win.after(0, lambda: status_var.set(
                f"已连接 {client.host}:{client.port} · {meta.get('width', '?')}×{meta.get('height', '?')} · 局域网直连（免费）"
            ))
        except Exception as exc:
            win.after(0, lambda: status_var.set(f"连接失败：{exc}"))
            return
        try:
            for jpeg_bytes in client.iter_stream_frames(stop_event=stop_event):
                if stop_event.is_set():
                    break
                frames += 1
                win.after(0, render_frame, jpeg_bytes)
                elapsed = time.time() - t0
                if elapsed >= 2.0:
                    fps_val = round(frames / elapsed, 1)
                    frames = 0
                    t0 = time.time()
                    win.after(0, lambda f=fps_val: status_var.set(
                        f"已连接 {client.host}:{client.port} · 实时 {f} fps · 鼠标/键盘已就绪"
                    ))
        except Exception as exc:
            if not stop_event.is_set():
                win.after(0, lambda: status_var.set(f"视频流断开：{exc}"))

    def on_close() -> None:
        stop_event.set()
        win.destroy()

    win.protocol("WM_DELETE_WINDOW", on_close)
    threading.Thread(target=stream_worker, daemon=True).start()
    return win
