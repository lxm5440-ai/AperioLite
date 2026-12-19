#!/usr/bin/env python3
"""生成 Muse 配对码文字文件，供用户复制整串粘贴到 AP 设备空间→Muse 接入。

同手机不能扫自己屏幕上的二维码，所以配对码以文字交付。
码里只有仓库+队列密钥，不含 GitHub 令牌：手机访问中转仓库还需
AP 里已填 GitHub 令牌（设置→账号网页登录生成后粘贴保存），
AP 粘贴连接时会明说缺哪一步，不假装连好。
密钥只写进输出文件，不打印到终端。
用法：make_pairing_code.py [输出文件]（默认 ~/workspace/your_files/AP配对码.txt）
"""
import json
import os
import sys

PAIRING = os.path.expanduser("~/.config/ap2-relay/pairing.json")


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else os.path.expanduser(
        "~/workspace/your_files/AP配对码.txt")
    with open(PAIRING) as f:
        pair = json.load(f)
    repo = pair.get("repo", "").strip().strip("/")
    secret = pair.get("secret", "")
    if not repo or len(secret) < 12:
        sys.exit("配对信息不完整：pairing.json 缺仓库或密钥，未生成")
    if "/" not in repo:
        repo = "lxm5440-ai/" + repo
    code = json.dumps({
        "app": "AP2", "kind": "muse-connect",
        "repo": repo, "secret": secret,
    }, ensure_ascii=False)
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, "w") as f:
        f.write("AP 配对码（整串复制，粘贴到 AP 设备空间→Muse 接入→粘贴连接；"
                "不要发给别人）\n")
        f.write(code + "\n")
    os.chmod(out, 0o600)
    print("已生成配对码文件：" + out + "（含密钥，未打印内容）")


if __name__ == "__main__":
    main()
