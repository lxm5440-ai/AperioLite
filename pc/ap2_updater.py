# -*- coding: utf-8 -*-
"""Verified self-update for portable and per-user installed AP PC builds."""
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

OWNER = "lxm5440-ai"
REPO = "AperioLite"
MANIFEST_URL = f"https://github.com/{OWNER}/{REPO}/releases/download/pc-latest/pc-update.json"
MAX_MANIFEST = 256 * 1024
USER_AGENT = "AP-PC-Updater/1"


def _download(url, target, expected_size=None, expected_sha256=None):
    if not url.startswith("https://github.com/") and not url.startswith("https://raw.githubusercontent.com/"):
        raise ValueError("更新地址不在受信任的 GitHub 域名")
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    h = hashlib.sha256()
    size = 0
    with urllib.request.urlopen(req, timeout=45) as response, open(target, "wb") as out:
        while True:
            chunk = response.read(1024 * 1024)
            if not chunk:
                break
            size += len(chunk)
            if expected_size and size > int(expected_size):
                raise ValueError("下载文件超过清单声明大小")
            h.update(chunk)
            out.write(chunk)
    if expected_size is not None and size != int(expected_size):
        raise ValueError("下载文件大小校验失败")
    if expected_sha256 and h.hexdigest().lower() != str(expected_sha256).lower():
        raise ValueError("SHA-256 校验失败")
    return size, h.hexdigest()


def fetch_manifest():
    req = urllib.request.Request(MANIFEST_URL, headers={"User-Agent": USER_AGENT, "Cache-Control": "no-cache"})
    with urllib.request.urlopen(req, timeout=15) as response:
        raw = response.read(MAX_MANIFEST + 1)
    if len(raw) > MAX_MANIFEST:
        raise ValueError("更新清单过大")
    data = json.loads(raw.decode("utf-8"))
    if not isinstance(data, dict) or data.get("schema") != 1:
        raise ValueError("不支持的更新清单格式")
    if not str(data.get("version", "")).strip():
        raise ValueError("更新清单缺少版本号")
    return data


def is_latest(manifest, current_version, current_hash):
    """Latest only when the published exe is byte-identical to ours.

    Version strings alone lied: every build shipped as "2.7", so a newer
    package with the same version was reported as already up to date and
    the delta was never reached. Hash decides; version is display only.
    """
    published = str(manifest.get("sha256", "")).strip().lower()
    if published and current_hash and published == str(current_hash).lower():
        return True
    if not published and str(manifest.get("version")) == str(current_version):
        return True
    return False


def stage_update(current_version, current_exe):
    manifest = fetch_manifest()
    exe = Path(current_exe).resolve()
    if not exe.is_file():
        raise FileNotFoundError("无法定位当前 AP 程序")
    current_hash = hashlib.sha256(exe.read_bytes()).hexdigest()
    if is_latest(manifest, current_version, current_hash):
        return None, manifest
    temp_dir = Path(tempfile.mkdtemp(prefix="ap-pc-update-"))
    staged = temp_dir / exe.name
    patch = manifest.get("patch") or {}
    patched = False
    if patch.get("from_sha256") == current_hash:
        patch_file = temp_dir / "update.bsdiff"
        try:
            _download(patch["url"], patch_file, patch.get("size"), patch.get("sha256"))
            import bsdiff4
            old = exe.read_bytes()
            result = bsdiff4.patch(old, patch_file.read_bytes())
            staged.write_bytes(result)
            if hashlib.sha256(result).hexdigest() != manifest["sha256"]:
                raise ValueError("差分结果 SHA-256 不匹配")
            patched = True
        except Exception:
            try:
                patch_file.unlink(missing_ok=True)
            except Exception:
                pass
            staged.unlink(missing_ok=True)
    if not patched:
        _download(manifest["url"], staged, manifest.get("size"), manifest["sha256"])
    return (exe, staged, temp_dir), manifest


def launch_replacement(exe, staged, temp_dir, pid=None):
    exe, staged, temp_dir = map(lambda p: Path(p).resolve(), (exe, staged, temp_dir))
    if not staged.is_file() or staged.stat().st_size < 1024:
        raise ValueError("更新文件无效")
    pid = int(pid or os.getpid())
    script = temp_dir / "apply-update.cmd"
    backup = exe.with_suffix(exe.suffix + ".ap-backup")
    image_name = exe.name
    lines = [
        "@echo off", "setlocal", "set /a tries=0",
        ":waitproc",
        f'tasklist /FI "PID eq {pid}" 2>NUL | find "{pid}" >NUL',
        "if errorlevel 1 goto replace",
        "set /a tries+=1",
        "if %tries% GEQ 120 goto abort",
        "timeout /t 1 /nobreak >NUL",
        "goto waitproc",
        ":replace",
        f'if exist "{backup}" del /f /q "{backup}"',
        f'move /y "{exe}" "{backup}" >NUL',
        "if errorlevel 1 goto abort",
        f'move /y "{staged}" "{exe}" >NUL',
        "if errorlevel 1 goto rollback",
        f'start "" "{exe}"',
        "set /a health=0",
        ":healthcheck",
        f'tasklist /FI "IMAGENAME eq {image_name}" 2>NUL | find /I "{image_name}" >NUL',
        "if not errorlevel 1 goto healthy",
        "set /a health+=1",
        "if %health% GEQ 20 goto rollback",
        "timeout /t 1 /nobreak >NUL",
        "goto healthcheck",
        ":healthy",
        f'del /f /q "{backup}"',
        f'rmdir /s /q "{temp_dir}"',
        "endlocal",
        "exit /b 0",
        ":rollback",
        f'if exist "{exe}" del /f /q "{exe}"',
        f'if exist "{backup}" move /y "{backup}" "{exe}" >NUL',
        f'if exist "{exe}" start "" "{exe}"',
        f'rmdir /s /q "{temp_dir}"',
        "endlocal",
        "exit /b 1",
        ":abort",
        # Old executable is untouched when it never exited or could not be backed up.
        f'rmdir /s /q "{temp_dir}"',
        "endlocal",
        "exit /b 2"
    ]
    script.write_text("\r\n".join(lines), encoding="utf-8")
    subprocess.Popen(["cmd.exe", "/c", "start", "", str(script)],
                     creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
