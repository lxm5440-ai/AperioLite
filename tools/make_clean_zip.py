#!/usr/bin/env python3
"""一键打干净源码包（复用 check_package_clean 排除规则）。

用法：
  python3 tools/make_clean_zip.py -o ../AP全部代码-v0.53.181-optimized.zip
  python3 tools/make_clean_zip.py -o out.zip --keep-clash-core
"""
import argparse
import pathlib
import sys
import zipfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))
import check_package_clean as cpc  # noqa: E402


def should_skip(rel: pathlib.Path, keep_clash_core: bool) -> bool:
    if ".git" in rel.parts:
        return True
    if keep_clash_core and rel.parts[:2] == ("pc", "clash-core") and rel.suffix == ".zip":
        return False
    return cpc.is_local(rel)


def main() -> int:
    ap = argparse.ArgumentParser(description="生成不含本机文件与缓存的干净源码 zip 包")
    ap.add_argument("-o", "--output", required=True, help="输出 zip 文件路径")
    ap.add_argument("--prefix", default=ROOT.name, help="压缩包内顶层目录名")
    ap.add_argument(
        "--keep-clash-core",
        action="store_true",
        help="保留 pc/clash-core/*.zip 离线核心（供电脑端离线构建）",
    )
    args = ap.parse_args()

    out_path = pathlib.Path(args.output).resolve()
    out_path.parent.mkdir(parents=True, exist_ok=True)
    added = 0
    skipped = 0

    with zipfile.ZipFile(out_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
        for path in sorted(ROOT.rglob("*")):
            if not path.is_file():
                continue
            rel = path.relative_to(ROOT)
            if should_skip(rel, args.keep_clash_core):
                skipped += 1
                continue
            if path.resolve() == out_path:
                continue
            arcname = (pathlib.PurePosixPath(args.prefix) / rel.as_posix()).as_posix()
            zf.write(path, arcname)
            added += 1

    size_mb = out_path.stat().st_size / (1024 * 1024)
    print(f"已生成干净源码包：{out_path}（{added} 个文件，排除 {skipped} 个本机/缓存文件，{size_mb:.2f} MB）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
