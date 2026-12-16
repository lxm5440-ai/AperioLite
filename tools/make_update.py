#!/usr/bin/env python3
"""生成 AP2 增量更新差分包 + update.json 清单。

用法（新版签名包做好之后跑）：
  python3 tools/make_update.py 旧版签名.apk 新版签名.apk \
      --from-version-name 0.53.43 --from-version-code 118 \
      --version-name 0.53.43 --version-code 118 \
      --apk-url https://github.com/lxm5440-ai/AperioLite/releases/download/v0.53.43/AP2-v0.53.43-signed.apk \
      --patch-url https://github.com/lxm5440-ai/AperioLite/releases/download/v0.53.43/ap2-117-to-118.patch \
      --out-dir /tmp/ap2-update

然后把 新版整包、.patch、update.json 三个文件一起传到 GitHub Release
（该 Release 设为 latest）。AP2 点「检查更新」会读
releases/latest/download/update.json：版本对得上只下差分包合成，
对不上自动下整包。合成结果与新版整包逐字节一致，签名不变。

差分格式 AP2PATCH1（与 core/Updater.kt 的合成逻辑对应，改格式两边一起改）：
  头：魔数 "AP2PATCH1" + 旧大小/新大小（8 字节大端各一）
      + 旧包 SHA-256（32 字节）+ 新包 SHA-256（32 字节）
  其余：zlib 压缩的操作流，操作为
      0x00 COPY   变长整数 旧包偏移 + 变长整数 长度
      0x01 INSERT 变长整数 长度 + 原始字节
      0x02 END
  变长整数：每字节低 7 位为数据、高位为续接标记（小端序）。
"""
import argparse
import hashlib
import json
import os
import re
import sys
import zlib

MAGIC = b"AP2PATCH1"
WINDOW = 1024        # 匹配窗口：新包里找这么长一段在旧包出现过才算命中
STEP = 128           # 未命中时前进的步长（越小差分越小、生成越慢）


def sha256(data: bytes) -> bytes:
    return hashlib.sha256(data).digest()


def varint(n: int) -> bytes:
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def common_prefix(a: bytes, ai: int, b: bytes, bi: int, limit: int) -> int:
    """a[ai:] 与 b[bi:] 的公共前缀长度（最多 limit），分块比较走 C 速度。"""
    n = 0
    while n < limit:
        chunk = min(65536, limit - n)
        if a[ai + n:ai + n + chunk] == b[bi + n:bi + n + chunk]:
            n += chunk
            continue
        # 块内逐字节找第一个不同
        sa = a[ai + n:ai + n + chunk]
        sb = b[bi + n:bi + n + chunk]
        for i in range(chunk):
            if sa[i] != sb[i]:
                return n + i
        return n + chunk
    return n


def delta_segment(old: bytes, seg: bytes, lo: int, hi: int,
                  window: int = WINDOW, step: int = STEP):
    """把 seg 表示成对 old[lo:hi] 的 COPY/INSERT 操作。

    用 bytes.find（C 速度）在旧包对应区域找窗口，不受内容平移影响；
    找不到就攒成 INSERT（之后整体 zlib 压缩）。
    """
    ops = []
    literal_start = 0
    pos = 0
    while pos + window <= len(seg):
        off = old.find(seg[pos:pos + window], lo, hi)
        if off < 0:
            pos += step
            continue
        length = window + common_prefix(
            old, off + window, seg, pos + window,
            min(hi - off, len(seg) - pos) - window)
        if pos > literal_start:
            ops.append(("insert", seg[literal_start:pos]))
        ops.append(("copy", off, length))
        pos += length
        literal_start = pos
    if literal_start < len(seg):
        ops.append(("insert", seg[literal_start:]))
    return ops


def parse_entries(data: bytes):
    """解析 ZIP 本地文件头序列，返回 ([(名字, 头起, 数据起, 数据止)], 尾部起点)。

    APK 条目大小都写在本地头里（无 data descriptor）；解析不动就返回 None，
    调用方退回整文件差分。
    """
    import struct
    entries = []
    pos = 0
    while data[pos:pos + 4] == b"PK\x03\x04":
        if pos + 30 > len(data):
            return None
        (_ver, flag, _method, _mt, _md, _crc, csize, _usize,
         nlen, elen) = struct.unpack_from("<HHHHHIIIHH", data, pos + 4)
        if flag & 0x8:      # 有 data descriptor，本地头里没有可靠大小
            return None
        name = data[pos + 30:pos + 30 + nlen].decode("utf-8", "replace")
        data_start = pos + 30 + nlen + elen
        data_end = data_start + csize
        if data_end > len(data):
            return None
        entries.append((name, pos, data_start, data_end))
        pos = data_end
    if not entries:
        return None
    return entries, pos


def make_ops(old: bytes, new: bytes):
    """生成 COPY/INSERT 操作序列，拼起来正好是 new。

    按 ZIP 条目对齐：没变的条目整段从旧包 COPY（哪怕位置平移了），
    变了的条目只对它的数据做差分，尾部（签名块+中央目录）对旧尾部差分。
    解析不了 ZIP 时退回整文件差分（慢一些、包大一些，但照样正确）。
    """
    parsed_old = parse_entries(old)
    parsed_new = parse_entries(new)
    if not parsed_old or not parsed_new:
        return delta_segment(old, new, 0, len(old), window=4096, step=1024)
    old_entries, old_tail = parsed_old
    new_entries, new_tail = parsed_new
    old_by_name = {}
    for name, hs, ds, de in old_entries:
        old_by_name.setdefault(name, []).append((hs, ds, de))
    ops = []
    for name, hs, ds, de in new_entries:
        cands = old_by_name.get(name)
        if cands:
            ohs, ods, ode = cands.pop(0)
            if old[ohs:ode] == new[hs:de]:
                ops.append(("copy", ohs, ode - ohs))   # 整条没变
                continue
            if old[ohs:ods] == new[hs:ds]:
                ops.append(("copy", ohs, ods - ohs))   # 头没变，只差分数据
            else:
                ops.append(("insert", new[hs:ds]))
            ops += delta_segment(old, new[ds:de], ods, ode)
        else:
            ops.append(("insert", new[hs:de]))          # 新增条目
    # 尾部：对齐填充 + 签名块 + 中央目录 + 结尾记录
    ops += delta_segment(old, new[new_tail:], old_tail, len(old),
                         window=512, step=128)
    return ops


def encode_patch(old: bytes, new: bytes) -> bytes:
    ops = make_ops(old, new)
    stream = bytearray()
    for op in ops:
        if op[0] == "copy":
            stream.append(0)
            stream += varint(op[1])
            stream += varint(op[2])
        else:
            stream.append(1)
            stream += varint(len(op[1]))
            stream += op[1]
    stream.append(2)
    header = (MAGIC
              + len(old).to_bytes(8, "big") + len(new).to_bytes(8, "big")
              + sha256(old) + sha256(new))
    return header + zlib.compress(bytes(stream), 9)


def apply_patch(old: bytes, patch: bytes) -> bytes:
    """本地自检用：按 Updater.kt 同样的逻辑合成，验证逐字节一致。"""
    if patch[:len(MAGIC)] != MAGIC: raise ValueError("魔数不对")
    p = len(MAGIC)
    old_size = int.from_bytes(patch[p:p + 8], "big"); p += 8
    new_size = int.from_bytes(patch[p:p + 8], "big"); p += 8
    old_sha = patch[p:p + 32]; p += 32
    new_sha = patch[p:p + 32]; p += 32
    if old_size != len(old) or old_sha != sha256(old): raise ValueError("旧包对不上")
    stream = zlib.decompress(patch[p:])
    out = bytearray()
    i = 0

    def read_varint():
        nonlocal i
        n = shift = 0
        while True:
            b = stream[i]; i += 1
            n |= (b & 0x7F) << shift
            if not b & 0x80:
                return n
            shift += 7

    while True:
        op = stream[i]; i += 1
        if op == 0:
            off, length = read_varint(), read_varint()
            out += old[off:off + length]
        elif op == 1:
            length = read_varint()
            out += stream[i:i + length]; i += length
        elif op == 2:
            break
        else:
            raise ValueError(f"未知操作 {op}")
    if len(out) != new_size or sha256(bytes(out)) != new_sha: raise ValueError("合成校验失败")
    return bytes(out)


def main():
    ap = argparse.ArgumentParser(description="生成 AP2 增量更新差分包和 update.json")
    ap.add_argument("old_apk")
    ap.add_argument("new_apk")
    ap.add_argument("--from-version-name", required=True)
    ap.add_argument("--from-version-code", required=True, type=int)
    ap.add_argument("--version-name", required=True)
    ap.add_argument("--version-code", required=True, type=int)
    ap.add_argument("--apk-url", required=True, help="新版整包在 Release 里的下载地址")
    ap.add_argument("--patch-url", required=True, help="差分包在 Release 里的下载地址")
    ap.add_argument("--out-dir", default=".")
    args = ap.parse_args()

    if args.from_version_code >= args.version_code:
        raise SystemExit("版本号没递增：from 必须小于新版")
    for name in (args.from_version_name, args.version_name):
        if not re.fullmatch(r"\d+\.\d+\.\d+", name):
            raise SystemExit(f"版本号格式不对：{name}")
    for url in (args.apk_url, args.patch_url):
        if not url.startswith("https://"):
            raise SystemExit(f"下载地址必须是 https：{url}")
    if not args.apk_url.endswith(".apk"):
        raise SystemExit("整包地址应以 .apk 结尾")
    if not args.patch_url.endswith(".patch"):
        raise SystemExit("差分包地址应以 .patch 结尾")
    old = open(args.old_apk, "rb").read()
    new = open(args.new_apk, "rb").read()
    if old == new:
        raise SystemExit("新旧包一模一样，没必要做差分")
    if len(old) < 1024 or len(new) < 1024:
        raise SystemExit("包太小，不像 APK，检查路径")
    patch = encode_patch(old, new)
    # 自检：合成必须与新包逐字节一致，否则不产出
    if apply_patch(old, patch) != new: raise SystemExit("自检失败：合成结果与新包不一致，不产出")

    os.makedirs(args.out_dir, exist_ok=True)
    patch_name = os.path.basename(args.patch_url)
    patch_path = os.path.join(args.out_dir, patch_name)
    with open(patch_path, "wb") as f:
        f.write(patch)
    manifest = {
        "versionName": args.version_name,
        "versionCode": args.version_code,
        "apkUrl": args.apk_url,
        "apkSize": len(new),
        "apkSha256": sha256(new).hex(),
        "patch": {
            "fromVersionName": args.from_version_name,
            "fromVersionCode": args.from_version_code,
            "fromSha256": sha256(old).hex(),
            "url": args.patch_url,
            "size": len(patch),
            "sha256": sha256(patch).hex(),
        },
    }
    manifest_path = os.path.join(args.out_dir, "update.json")
    with open(manifest_path, "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
    print(f"整包 {len(new)} 字节，差分包 {len(patch)} 字节"
          f"（整包的 {len(patch) * 100.0 / len(new):.1f}%），自检合成一致")
    print(f"已写 {patch_path} 和 {manifest_path}")
    print("把新版整包、差分包、update.json 一起传到 GitHub Release 并设为 latest。")


if __name__ == "__main__":
    sys.exit(main())
