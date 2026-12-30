# -*- coding: utf-8 -*-
"""Verified self-update for portable and per-user installed AP PC builds."""
import hashlib
import json
import os
import subprocess
import sys
import tempfile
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
    size = data.get("size")
    if not isinstance(size, int) or size <= 0:
        raise ValueError("更新清单文件大小无效")
    digest = str(data.get("sha256", "")).strip().lower()
    if len(digest) != 64 or any(ch not in "0123456789abcdef" for ch in digest):
        raise ValueError("更新清单 SHA-256 无效")
    trusted = f"https://github.com/{OWNER}/{REPO}/releases/download/pc-latest/"
    if data.get("url") != trusted + "AP2-PC.exe":
        raise ValueError("更新清单 EXE 地址不受信任")
    patch = data.get("patch")
    if patch is not None:
        if not isinstance(patch, dict):
            raise ValueError("更新清单差分信息无效")
        base = str(patch.get("from_sha256", "")).strip().lower()
        patch_hash = str(patch.get("sha256", "")).strip().lower()
        patch_size = patch.get("size")
        if len(base) != 64 or any(ch not in "0123456789abcdef" for ch in base):
            raise ValueError("差分基线 SHA-256 无效")
        if len(patch_hash) != 64 or any(ch not in "0123456789abcdef" for ch in patch_hash):
            raise ValueError("差分包 SHA-256 无效")
        if not isinstance(patch_size, int) or patch_size <= 0:
            raise ValueError("差分包大小无效")
        if patch.get("url") != trusted + "AP2-PC.bsdiff":
            raise ValueError("差分包地址不受信任")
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
    try:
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
                patch_file.unlink(missing_ok=True)
                staged.unlink(missing_ok=True)
        if not patched:
            _download(manifest["url"], staged, manifest.get("size"), manifest["sha256"])
        return (exe, staged, temp_dir), manifest
    except Exception:
        # A failed full-package fallback must not leave orphaned temp files.
        import shutil
        shutil.rmtree(temp_dir, ignore_errors=True)
        raise

def launch_replacement(exe, staged, temp_dir, pid=None):
    exe, staged, temp_dir = map(lambda p: Path(p).resolve(), (exe, staged, temp_dir))
    if not staged.is_file() or staged.stat().st_size < 1024:
        raise ValueError("更新文件无效")
    old_pid = int(pid or os.getpid())
    backup = exe.with_suffix(exe.suffix + ".ap-backup")
    script = temp_dir / "apply-update.ps1"

    def ps_quote(value):
        return "'" + str(value).replace("'", "''") + "'"

    # Track the exact process started by this update. Checking only the image
    # name can falsely pass when another AP2-PC.exe instance is already open.
    lines = [
        "$ErrorActionPreference = 'Stop'",
        f"$exe = {ps_quote(exe)}",
        f"$staged = {ps_quote(staged)}",
        f"$backup = {ps_quote(backup)}",
        f"$tempDir = {ps_quote(temp_dir)}",
        f"$oldProcessId = {old_pid}",
        "$deadline = (Get-Date).AddSeconds(120)",
        "while (Get-Process -Id $oldProcessId -ErrorAction SilentlyContinue) {",
        "  if ((Get-Date) -ge $deadline) { Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue; exit 2 }",
        "  Start-Sleep -Seconds 1",
        "}",
        "$newProcess = $null",
        "try {",
        "  if (Test-Path -LiteralPath $backup) { Remove-Item -LiteralPath $backup -Force }",
        "  Move-Item -LiteralPath $exe -Destination $backup -Force",
        "  Move-Item -LiteralPath $staged -Destination $exe -Force",
        "  $newProcess = Start-Process -FilePath $exe -PassThru",
        "  Start-Sleep -Seconds 15",
        "  $newProcess.Refresh()",
        "  if ($newProcess.HasExited) { throw '新版本启动后立即退出，准备回滚' }",
        "  Remove-Item -LiteralPath $backup -Force",
        "  Remove-Item -LiteralPath $tempDir -Recurse -Force",
        "  exit 0",
        "} catch {",
        "  if ($null -ne $newProcess) {",
        "    $newProcess.Refresh()",
        "    if (-not $newProcess.HasExited) { Stop-Process -Id $newProcess.Id -Force -ErrorAction SilentlyContinue }",
        "  }",
        "  if (Test-Path -LiteralPath $backup) {",
        "    if (Test-Path -LiteralPath $exe) { Remove-Item -LiteralPath $exe -Force -ErrorAction SilentlyContinue }",
        "    Move-Item -LiteralPath $backup -Destination $exe -Force",
        "    if (Test-Path -LiteralPath $exe) { Start-Process -FilePath $exe }",
        "  }",
        "  Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue",
        "  exit 1",
        "}",
    ]
    script.write_text("\r\n".join(lines), encoding="utf-8")
    flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    try:
        subprocess.Popen(
            ["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(script)],
            creationflags=flags,
        )
    except Exception:
        import shutil
        shutil.rmtree(temp_dir, ignore_errors=True)
        raise
