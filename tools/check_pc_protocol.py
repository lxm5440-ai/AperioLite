#!/usr/bin/env python3
"""AP 手机↔电脑跨端协议契约校验（CI 门禁，本地也可跑）。

唯一真源 pc/protocol.json。本脚本校验：
1 协议本身：kind 唯一、枚举合法、确认类有文案、参数形状齐全；
   仓库里只许有这一份 protocol.json。
2 电脑端：execute 分发的 kind 与协议逐一对齐；运行时确认表/
   危险词/help/能力清单/常量上限都来自协议（假造三平台探针
   对账能力条件）；ap2_pc.py 已拆分（主文件行数上限）。
3 手机端：聊天工具入口（PcCmd）与协议 phone=chat 逐一对齐，
   shell 走电脑页、memory-get 是别名；生成文件 PcProtocol.kt
   与协议重新生成结果逐字一致；PcControlTools/PcRelay/LanAuth
   用生成常量、不再抄表/写死协议数值。
4 文档与 CI 接线：README/入口对齐说明提到每个 kind；
   两个 workflow 都跑本校验，电脑端打包带 protocol.json
   和拆分模块。

跑法：python3 tools/check_pc_protocol.py（失败退 1 并逐条报）
"""
import importlib.util
import json
import os
import pathlib
import re
import sys
import tempfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
PC = ROOT / "pc"
APP = ROOT / "app/src/main/java/com/xlm/aperiolite"
errors = []
checks = [0]


def check(cond, msg):
    checks[0] += 1
    if not cond:
        errors.append(msg)


def load_gen():
    spec = importlib.util.spec_from_file_location(
        "gen_pc_protocol", ROOT / "tools/gen_pc_protocol.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def main():
    proto_path = PC / "protocol.json"
    check(proto_path.is_file(), "缺 pc/protocol.json")
    if errors:
        return report()
    proto = json.loads(proto_path.read_text(encoding="utf-8"))
    kinds = proto["kinds"]
    names = [k["kind"] for k in kinds]
    name_set = set(names)

    # 1 协议本身 + 唯一一份
    check(len(names) == len(name_set), "protocol.json kind 有重复")
    check(len(names) >= 70, "protocol.json kind 数异常：%d" % len(names))
    for k in kinds:
        check(k["text_req"] in ("none", "optional", "required"),
              "%s text_req 不合法" % k["kind"])
        check(k["confirm"] in ("never", "always", "dangerous",
                               "per-item"),
              "%s confirm 不合法" % k["kind"])
        check(k["phone"] in ("chat", "pc-page", "alias"),
              "%s phone 不合法" % k["kind"])
        check(bool(k["text"].strip()), "%s 缺参数形状 text" % k["kind"])
        if k["confirm"] == "always":
            check(bool(k.get("confirm_label")),
                  "%s 确认类缺 confirm_label" % k["kind"])
        else:
            check("confirm_label" not in k,
                  "%s 非确认类不该有 confirm_label" % k["kind"])
    copies = [p for p in ROOT.rglob("protocol.json")
              if "build" not in p.parts and ".git" not in p.parts]
    check(copies == [proto_path],
          "protocol.json 只许一份，找到：%s" % copies)
    confirm = {k["kind"] for k in kinds if k["confirm"] == "always"}
    chat = {k["kind"] for k in kinds if k["phone"] == "chat"}

    # 2 电脑端分发与运行时表
    main_src = (PC / "ap2_pc.py").read_text(encoding="utf-8")
    inner = main_src[main_src.index("def _execute_inner"):]
    inner = inner[:inner.index("\ndef main(")]
    dispatch = set(re.findall(r'kind == "([a-z-]+)"', inner))
    for t in re.findall(r'kind in \(([^)]*)\)', inner):
        dispatch |= set(re.findall(r'"([a-z-]+)"', t))
    check(dispatch == name_set,
          "电脑分发 kind 与协议不一致：分发多 %s，协议多 %s"
          % (sorted(dispatch - name_set), sorted(name_set - dispatch)))
    check(len(main_src.splitlines()) <= 1600,
          "ap2_pc.py 又涨回巨型文件：%d 行（拆分后应 ≤1600）"
          % len(main_src.splitlines()))
    for mod in ("ap2_protocol.py", "ap2_handlers.py",
                "ap2_transport.py", "ap2_natural.py"):
        check((PC / mod).is_file(), "缺拆分模块 pc/%s" % mod)

    tmp = tempfile.mkdtemp(prefix="ap2-protocol-check-")
    os.environ.setdefault("AP2_PC_DATA_DIR", tmp)
    os.environ.setdefault("AP2_PC_LOG", os.path.join(tmp, "x.log"))
    sys.path.insert(0, str(PC))
    import ap2_pc
    import ap2_protocol
    check(set(ap2_pc.CONFIRM_REQUIRED) == confirm,
          "电脑 CONFIRM_REQUIRED 与协议确认类不一致")
    check(ap2_pc.DANGEROUS == proto["dangerous_shell_words"],
          "电脑 shell 危险词与协议不一致")
    for name in names:
        check(name in ap2_pc.HELP_TEXT, "help 缺 kind %s" % name)
    check(ap2_pc.LAN_PORT == proto["constants"]["lan_port"],
          "电脑 LAN_PORT 与协议不一致")
    check(ap2_pc.PAIR_CODE_LENGTH == proto["constants"]["pair_code_length"],
          "电脑配对码长度与协议不一致")
    check(len(ap2_pc.new_pair_code()) == proto["constants"]["pair_code_length"],
          "电脑生成的配对码长度与协议不一致")
    check(ap2_pc.RESULT_MAX == proto["constants"]["result_max"],
          "电脑 RESULT_MAX 与协议不一致")
    check(ap2_pc.BATCH_MAX == proto["constants"]["batch_max"],
          "电脑 BATCH_MAX 与协议不一致")
    check(ap2_pc.LAN_AUTH_WINDOW_MS
          == proto["constants"]["lan_auth_window_ms"],
          "电脑签名窗与协议不一致")
    check(ap2_pc.LAN_AUTH_ITERATIONS
          == proto["constants"]["lan_auth_iterations"],
          "电脑 PBKDF2 轮数与协议不一致")
    check(list(ap2_pc.LAN_AUTH_HEADERS)
          == proto["constants"]["lan_auth_headers"],
          "电脑签名头名与协议不一致")
    # 能力条件：Windows 全工具应声明全部 kind；无工具时只剩
    # always 类 + 平台类，不许声明 ui-*/clash/screenshot 假能力
    win_caps = ap2_protocol.capabilities_for(
        "windows", lambda t: "/usr/bin/" + t, lambda m: True,
        lambda: True)
    check(set(win_caps) == name_set,
          "Windows 全工具能力清单应为全部 kind，差 %s"
          % sorted(name_set - set(win_caps)))
    bare_linux = ap2_protocol.capabilities_for(
        "linux", lambda t: None, lambda m: False, lambda: False)
    for absent in ("ui-click", "clash", "screenshot", "type-text"):
        check(absent not in bare_linux,
              "Linux 无工具不该声明 %s" % absent)

    # 3 手机端入口与生成文件
    tools_src = (APP / "tools/PcControlTools.kt").read_text(
        encoding="utf-8")
    pccmd = set(re.findall(r'PcCmd\("([a-z-]+)"', tools_src))
    if 'PcCmd(if (unzip) "unzip" else "zip"' in tools_src:
        pccmd |= {"zip", "unzip"}
    check(pccmd == chat,
          "手机聊天入口 kind 与协议 phone=chat 不一致：入口多 %s，"
          "协议多 %s" % (sorted(pccmd - chat), sorted(chat - pccmd)))
    main_kt = (APP / "ui/MainActivity.kt").read_text(encoding="utf-8")
    check(bool(re.search(
        r'PcRelay\.sendCommand\(\s*store,\s*"agent-chat"\s*,', main_kt)),
        "agent-chat 应有电脑页自然语言对话入口（协议 phone=pc-page）")
    check("PC_CONFIRM_KINDS = setOf" not in tools_src
          and "PC_READ_KINDS = setOf" not in tools_src
          and "PC_CONTENT_KINDS = setOf" not in tools_src,
          "PcControlTools 又抄了 kind 表，应读 PcProtocol 生成常量")
    check("PcProtocol.CONFIRM_KINDS" in tools_src
          and "PcProtocol.READ_KINDS" in tools_src
          and "PcProtocol.CONTENT_KINDS" in tools_src,
          "PcControlTools 没用 PcProtocol 生成常量")
    gen = load_gen()
    generated = (APP / "core/PcProtocol.kt").read_text(
        encoding="utf-8")
    check(generated == gen.render(proto),
          "PcProtocol.kt 与 protocol.json 不一致：改协议后跑 "
          "python3 tools/gen_pc_protocol.py 重新生成")
    relay_src = (APP / "core/PcRelay.kt").read_text(encoding="utf-8")
    for const in ("CLOUD_TEXT_MAX", "COMMAND_EXPIRE_MS",
                  "REPLY_WAIT_MS", "RESULT_MAX", "P2P_TEXT_MAX",
                  "UDP_PAYLOAD_MAX"):
        check("PcProtocol." + const in relay_src,
              "PcRelay 没用 PcProtocol.%s" % const)
    for lit in ("take(4000)", "180_000L", "120_000L", "55_000",
                "> 60000", "result.length > 8000"):
        check(lit not in relay_src,
              "PcRelay 又写死协议数值 %s" % lit)
    lanauth_src = (APP / "core/LanAuth.kt").read_text(encoding="utf-8")
    check("PcProtocol.LAN_AUTH_WINDOW_MS" in lanauth_src
          and "PcProtocol.LAN_AUTH_ITERATIONS" in lanauth_src,
          "LanAuth 没用 PcProtocol 签名常量")
    check("PcProtocol.PAIR_CODE_LENGTH" in lanauth_src,
          "LanAuth 配对码长度必须读取 PcProtocol 生成常量")
    check("PcProtocol.LAN_PORT" in relay_src,
          "PcRelay 默认端口必须读取 PcProtocol 生成常量")

    # 4 文档与 CI 接线
    for doc in ("pc/README.md", "pc/手机入口对齐说明.md"):
        text = (ROOT / doc).read_text(encoding="utf-8")
        missing = [n for n in names if n not in text]
        check(not missing, "%s 没提到 kind：%s" % (doc, missing))
        check("protocol.json" in text,
              "%s 没说明 protocol.json 是唯一真源" % doc)
    for wf in (".github/workflows/build.yml",
               ".github/workflows/pc-build.yml"):
        text = (ROOT / wf).read_text(encoding="utf-8")
        check("check_pc_protocol.py" in text,
              "%s 没跑协议契约校验" % wf)
    pc_wf = (ROOT / ".github/workflows/pc-build.yml").read_text(
        encoding="utf-8")
    for needle in ('--add-data "protocol.json;."',
                   "--hidden-import ap2_protocol",
                   "--hidden-import ap2_handlers",
                   "--hidden-import ap2_transport"):
        check(needle in pc_wf,
              "pc-build 打包缺 %s（exe 会缺协议/模块）" % needle)
    return report(len(names), len(confirm))


def report(n_kinds=0, n_confirm=0):
    if errors:
        print("协议契约校验失败（%d 项检查，%d 条问题）："
              % (checks[0], len(errors)))
        for e in errors:
            print(" - " + e)
        return 1
    print("协议契约校验通过：%d 项检查，%d 种 kind，确认类 %d 种，"
          "两端 kind/参数/确认一致" % (checks[0], n_kinds, n_confirm))
    return 0


if __name__ == "__main__":
    sys.exit(main())
