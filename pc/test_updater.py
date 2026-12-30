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


# The replacement script must validate the process it launched, not any
# unrelated AP2-PC.exe instance, and must retain a rollback path.
def _test_replacement_script():
    with tempfile.TemporaryDirectory(prefix="ap updater script ") as root:
        base = Path(root) / "O'Neil"
        base.mkdir()
        exe = base / "AP2-PC.exe"
        exe.write_bytes(b"old executable")
        temp_dir = base / "staging"
        temp_dir.mkdir()
        staged = temp_dir / exe.name
        staged.write_bytes(b"N" * 2048)
        with patch.object(u.subprocess, "Popen") as popen:
            u.launch_replacement(exe, staged, temp_dir, pid=12345)
        script = temp_dir / "apply-update.ps1"
        source = script.read_text(encoding="utf-8")
        assert "$oldProcessId = 12345" in source
        assert "Get-Process -Id $oldProcessId" in source
        assert "$newProcess = Start-Process -FilePath $exe -PassThru" in source
        assert "$newProcess.HasExited" in source
        assert "Move-Item -LiteralPath $backup -Destination $exe -Force" in source
        assert "tasklist" not in source.lower()
        assert "O''Neil" in source
        args = popen.call_args.args[0]
        assert args[0].lower().endswith("powershell.exe")
        assert "-File" in args and str(args[-1]).endswith("apply-update.ps1"), args


_test_replacement_script()
print("test_updater replacement health-check script ok")


# Manifest metadata is part of the trust boundary, not just download metadata.
import io
import json


def _test_manifest_validation():
    digest = "a" * 64
    trusted = "https://github.com/lxm5440-ai/AperioLite/releases/download/pc-latest/"
    valid = {
        "schema": 1,
        "version": "2.8.298",
        "url": trusted + "AP2-PC.exe",
        "size": 4096,
        "sha256": digest,
        "patch": {
            "from_sha256": "b" * 64,
            "url": trusted + "AP2-PC.bsdiff",
            "size": 1024,
            "sha256": "c" * 64,
        },
    }

    def read_manifest(data):
        raw = json.dumps(data).encode("utf-8")
        with patch.object(u.urllib.request, "urlopen", return_value=io.BytesIO(raw)):
            return u.fetch_manifest()

    assert read_manifest(valid)["version"] == "2.8.298"
    invalid_cases = []
    bad = dict(valid); bad["size"] = 0; invalid_cases.append(bad)
    bad = dict(valid); bad["sha256"] = "not-a-hash"; invalid_cases.append(bad)
    bad = dict(valid); bad["url"] = "https://example.com/AP2-PC.exe"; invalid_cases.append(bad)
    bad = dict(valid); bad["patch"] = dict(valid["patch"], from_sha256="bad"); invalid_cases.append(bad)
    bad = dict(valid); bad["patch"] = dict(valid["patch"], url="https://example.com/update.bsdiff"); invalid_cases.append(bad)
    for data in invalid_cases:
        try:
            read_manifest(data)
        except ValueError:
            continue
        raise AssertionError("invalid update manifest was accepted")


_test_manifest_validation()
print("test_updater manifest validation ok")

# If the handoff process cannot be started, staged files must not be orphaned.
def _test_replacement_launch_failure_cleanup():
    with tempfile.TemporaryDirectory(prefix="ap updater launch ") as root:
        base = Path(root)
        exe = base / "AP2-PC.exe"
        exe.write_bytes(b"old executable")
        temp_dir = base / "staging"
        temp_dir.mkdir()
        staged = temp_dir / exe.name
        staged.write_bytes(b"N" * 2048)
        with patch.object(u.subprocess, "Popen", side_effect=OSError("powershell unavailable")):
            try:
                u.launch_replacement(exe, staged, temp_dir, pid=12345)
            except OSError:
                pass
            else:
                raise AssertionError("replacement launch failure was hidden")
        assert not temp_dir.exists(), "failed replacement launch left staging directory"
        assert exe.read_bytes() == b"old executable"


_test_replacement_launch_failure_cleanup()
print("test_updater replacement launch cleanup ok")

