#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Build and verify a bsdiff delta plus the PC update manifest."""
import argparse
import hashlib
import json
import os
import re
from pathlib import Path
import bsdiff4


def sha(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--old", required=True)
    p.add_argument("--new", required=True)
    p.add_argument("--version", required=True)
    p.add_argument("--patch", required=True)
    p.add_argument("--manifest", required=True)
    p.add_argument("--base-version", required=True)
    p.add_argument("--build", default="")
    a = p.parse_args()
    # Unique version per build without touching the workflow file:
    # source VERSION (e.g. 2.8) + Actions run number (e.g. 2.8.175).
    # Old clients compare version strings, so this is what lets a 2.7
    # install see the update at all; new clients decide by exe hash.
    src = Path(__file__).with_name("ap2_pc.py")
    m = re.search(r'^VERSION = "([^"]+)"', src.read_text(encoding="utf-8"), re.M) if src.is_file() else None
    run = os.environ.get("GITHUB_RUN_NUMBER", "").strip()
    if m and run:
        a.version = "%s.%s" % (m.group(1), run)
        a.build = run
    old, new, patch = Path(a.old), Path(a.new), Path(a.patch)
    old_bytes, new_bytes = old.read_bytes(), new.read_bytes()
    delta = bsdiff4.diff(old_bytes, new_bytes)
    patch.parent.mkdir(parents=True, exist_ok=True)
    patch.write_bytes(delta)
    rebuilt = bsdiff4.patch(old_bytes, delta)
    if rebuilt != new_bytes:
        raise SystemExit("bsdiff round-trip verification failed")
    data = {
        "schema": 1,
        "version": a.version,
        "build": a.build,
        "url": "https://github.com/lxm5440-ai/AperioLite/releases/download/pc-latest/AP2-PC.exe",
        "size": len(new_bytes),
        "sha256": hashlib.sha256(new_bytes).hexdigest(),
        "patch": {
            "from_version": a.base_version,
            "from_sha256": sha(old),
            "url": "https://github.com/lxm5440-ai/AperioLite/releases/download/pc-latest/AP2-PC.bsdiff",
            "size": len(delta),
            "sha256": hashlib.sha256(delta).hexdigest()
        }
    }
    Path(a.manifest).write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
