"""Desktop capture backend and truthful failure behavior regression tests."""
import sys
import types
from unittest import mock

from PIL import Image
import ap2_screen_capture as capture
from pathlib import Path


# MSS path is preferred on Windows and returns a fresh RGB image.
class Shot:
    width = 2
    height = 1
    size = (2, 1)
    rgb = bytes([255, 0, 0, 0, 255, 0])


class FakeMSS:
    monitors = [{}, {"left": 0, "top": 0, "width": 2, "height": 1}]
    def __enter__(self):
        return self
    def __exit__(self, *args):
        return False
    def grab(self, monitor):
        assert monitor == self.monitors[0]
        return Shot()


fake_module = types.SimpleNamespace(mss=FakeMSS)
with mock.patch.dict(sys.modules, {"mss": fake_module}):
    with mock.patch.object(capture.os, "name", "nt"):
        image, backend = capture.capture_desktop()
assert backend == "mss"
assert image.mode == "RGB" and image.size == (2, 1)
assert image.getpixel((0, 0)) == (255, 0, 0)


# Pillow remains a compatibility fallback when MSS is unavailable/fails.
fallback = Image.new("RGB", (3, 2), (12, 34, 56))
with mock.patch.object(capture.os, "name", "nt"):
    with mock.patch.dict(sys.modules, {"mss": None}):
        with mock.patch.object(capture.ImageGrab, "grab", return_value=fallback):
            image, backend = capture.capture_desktop()
assert backend == "pillow" and image.size == (3, 2)


# A failed capture must raise instead of returning an old/cached frame.
with mock.patch.object(capture.os, "name", "nt"):
    with mock.patch.dict(sys.modules, {"mss": None}):
        with mock.patch.object(capture.ImageGrab, "grab", side_effect=OSError("display unavailable")):
            try:
                capture.capture_desktop()
                raise AssertionError("capture failure must not be hidden")
            except RuntimeError as exc:
                assert "Pillow" in str(exc)

# Remote touch coordinates must use the same capture backend as the displayed frame.
transport_source = (Path(__file__).resolve().parent / "ap2_transport.py").read_text(encoding="utf-8")
input_block = transport_source.split('if path == "/input":', 1)[1].split('if path == "/command":', 1)[0]
assert "ap2_screen_capture.capture_desktop()" in input_block
assert "ImageGrab.grab()" not in input_block

# MSS path must be attempted before Pillow fallback is imported.
capture_source = (Path(__file__).resolve().parent / "ap2_screen_capture.py").read_text(encoding="utf-8")
mss_attempt = capture_source.index("import mss")
pillow_fallback = capture_source.index("from PIL import ImageGrab")
assert mss_attempt < pillow_fallback
assert "from PIL import Image" in capture_source[:pillow_fallback]

# Stream faults must be logged instead of silently disappearing.
transport_source = (Path(__file__).resolve().parent / "ap2_transport.py").read_text(encoding="utf-8")
assert 'screen stream stopped unexpectedly:' in transport_source
assert 'screen stream socket error:' in transport_source

print("test_screen_capture ok")
