"""Desktop capture backend and truthful failure behavior regression tests."""
import sys
import types
from unittest import mock

from PIL import Image
import ap2_screen_capture as capture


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

print("test_screen_capture ok")
