# -*- coding: utf-8 -*-
"""Update判定: same version but different hash must update (2.7 bug)."""
import ap2_updater as u

m = {"version": "2.7.175", "sha256": "aa" * 32}
assert u.is_latest(m, "2.7.175", "aa" * 32) is True
assert u.is_latest(m, "2.7", "bb" * 32) is False
# The shipped bug: manifest and client both "2.7", package already newer.
m2 = {"version": "2.7", "sha256": "cc" * 32}
assert u.is_latest(m2, "2.7", "bb" * 32) is False
assert u.is_latest(m2, "2.7", "cc" * 32) is True
# No hash in manifest: fall back to version equality.
assert u.is_latest({"version": "2.7"}, "2.7", "bb" * 32) is True
assert u.is_latest({"version": "2.7.9"}, "2.7", "bb" * 32) is False
print("test_updater ok")


# Exercise the actual staging path: valid delta applies; invalid delta falls
# back to the verified full EXE rather than leaving a partial update behind.
import hashlib
import shutil
import tempfile
from pathlib import Path
from unittest.mock import patch
import bsdiff4


def _exercise_staging(patch_bytes, expected_downloads):
    old_bytes = b"AP old executable " * 512
    new_bytes = b"AP new executable " * 512
    old_hash = hashlib.sha256(old_bytes).hexdigest()
    new_hash = hashlib.sha256(new_bytes).hexdigest()
    patch_hash = hashlib.sha256(patch_bytes).hexdigest()
    downloads = []
    with tempfile.TemporaryDirectory(prefix="ap-updater-test-") as root:
        exe = Path(root) / "AP2-PC.exe"
        exe.write_bytes(old_bytes)
        manifest = {
            "schema": 1,
            "version": "2.8.test",
            "url": "https://github.com/lxm5440-ai/AperioLite/releases/download/pc-latest/AP2-PC.exe",
            "size": len(new_bytes),
            "sha256": new_hash,
            "patch": {
                "from_sha256": old_hash,
                "url": "https://github.com/lxm5440-ai/AperioLite/releases/download/pc-latest/AP2-PC.bsdiff",
                "size": len(patch_bytes),
                "sha256": patch_hash,
            },
        }

        def fake_download(url, target, expected_size=None, expected_sha256=None):
            target = Path(target)
            payload = patch_bytes if target.name == "update.bsdiff" else new_bytes
            assert len(payload) == int(expected_size)
            assert hashlib.sha256(payload).hexdigest() == expected_sha256
            target.write_bytes(payload)
            downloads.append(target.name)
            return len(payload), hashlib.sha256(payload).hexdigest()

        with patch.object(u, "fetch_manifest", return_value=manifest), patch.object(
            u, "_download", side_effect=fake_download
        ):
            staged, received = u.stage_update("2.8", exe)
        assert received["version"] == "2.8.test"
        assert staged is not None
        original, staged_exe, temp_dir = staged
        try:
            assert original == exe.resolve()
            assert Path(staged_exe).read_bytes() == new_bytes
            assert downloads == expected_downloads, downloads
        finally:
            shutil.rmtree(temp_dir, ignore_errors=True)


_valid_delta_old = b"AP old executable " * 512
_valid_delta_new = b"AP new executable " * 512
_valid_delta = bsdiff4.diff(_valid_delta_old, _valid_delta_new)
_exercise_staging(_valid_delta, ["update.bsdiff"])
_exercise_staging(b"not-a-valid-bsdiff-patch", ["update.bsdiff", "AP2-PC.exe"])
print("stage_update delta and full fallback ok")
