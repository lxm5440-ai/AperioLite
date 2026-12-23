#!/usr/bin/env python3
"""打包前本机文件检查（2026-12-23 瘦身收口）。

为什么需要它：.gitignore 只管 git，手动压源码包
（发给别人评审/备份）时压缩工具不读 .gitignore，
本机文件会整份进包——pc/ap2-memory.json（本机记忆）、
local.properties（本机 SDK 路径）、pc 日志/锁、
__pycache__、22MB 的 clash 核心 zip 都曾是这种风险。

用法：
  python3 tools/check_package_clean.py
      列出当前树里存在的本机文件；有未被 .gitignore
      覆盖的直接报错退出 1（先补忽略规则再打包）。
  python3 tools/check_package_clean.py --excludes
      只打印相对路径清单，供 zip -x / tar --exclude
      逐条排除（手动打包必须带上）。
"""
import fnmatch
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent

# 本机文件形状：名字或路径片段命中即算
LOCAL_NAMES = {
    "local.properties", "ap2-memory.json", "ap2_pc_config.json",
    "ap2_pc.lock", "ap2_pc.log", ".DS_Store", "Thumbs.db",
    "配对信息.txt", "配对二维码.png",
}
LOCAL_SUFFIXES = (".pyc", ".pyo", ".iml", ".keystore", ".jks",
                  ".apk", ".aab")
LOCAL_DIRS = {"__pycache__", ".gradle", ".idea", "captures"}
LOCAL_PATH_PARTS = (
    ("pc", "clash"),          # 订阅配置/解包核心/日志
    ("pc", "build"), ("pc", "dist"), ("app", "build"),
)


def is_local(rel: pathlib.Path) -> bool:
    parts = rel.parts
    if rel.name in LOCAL_NAMES:
        return True
    if rel.name.startswith("ap2_pc.log.") or \
            rel.name.startswith("ap2_pc_config.json.bad-"):
        return True
    if rel.suffix in LOCAL_SUFFIXES:
        return True
    if any(p in LOCAL_DIRS for p in parts):
        return True
    if parts[:2] == ("pc", "clash-core") and \
            rel.suffix == ".zip":
        return True
    for prefix in LOCAL_PATH_PARTS:
        if parts[:len(prefix)] == prefix:
            return True
    return False


def gitignore_patterns():
    pats = []
    for gi in (ROOT / ".gitignore", ROOT / "pc" / ".gitignore"):
        if not gi.is_file():
            continue
        base = gi.parent.relative_to(ROOT)
        for line in gi.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            pats.append((base, line))
    return pats


def covered(rel: pathlib.Path, pats) -> bool:
    for base, pat in pats:
        # 规则相对于它所在的 .gitignore 目录
        try:
            sub = rel.relative_to(base) if str(base) != "." \
                else rel
        except ValueError:
            continue
        p = pat.rstrip("/")
        if fnmatch.fnmatch(sub.as_posix(), p) or \
                fnmatch.fnmatch(sub.name, p) or \
                fnmatch.fnmatch(sub.as_posix(), p + "/*") or \
                any(fnmatch.fnmatch(part, p)
                    for part in sub.parts):
            return True
    return False


def main() -> int:
    found = []
    for path in sorted(ROOT.rglob("*")):
        if ".git" in path.parts:
            continue
        rel = path.relative_to(ROOT)
        if is_local(rel):
            found.append(rel)
    if "--excludes" in sys.argv:
        for rel in found:
            print(rel.as_posix())
        return 0
    pats = gitignore_patterns()
    uncovered = [r for r in found if not covered(r, pats)]
    if found:
        print("树里存在的本机文件（打包必须排除）：")
        for rel in found:
            mark = "已忽略" if covered(rel, pats) else "未忽略!"
            print(f"  [{mark}] {rel.as_posix()}")
    else:
        print("没有本机文件，树是干净的。")
    if uncovered:
        print("有本机文件没被 .gitignore 覆盖，先补规则再打包：")
        for rel in uncovered:
            print(f"  {rel.as_posix()}")
        return 1
    print("全部本机文件已被 .gitignore 覆盖；手动压包时"
          "用 --excludes 清单逐条排除。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
