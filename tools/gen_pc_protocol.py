#!/usr/bin/env python3
"""从 pc/protocol.json 生成手机端 PcProtocol.kt。

protocol.json 是 AP 手机↔电脑跨端协议唯一真源：电脑端运行时
读它（pc/ap2_protocol.py），手机端用本脚本生成常量文件
app/src/main/java/com/xlm/aperiolite/core/PcProtocol.kt。
改协议先改 protocol.json，再跑本脚本重新生成，一起提交；
CI 的 tools/check_pc_protocol.py 会校验生成文件没过期、
两端 kind/参数/确认一致。生成文件勿手改。
"""
import json
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
PROTOCOL_JSON = ROOT / "pc" / "protocol.json"
OUT = (ROOT / "app/src/main/java/com/xlm/aperiolite/core"
       / "PcProtocol.kt")


def _kt_str(s):
    return '"' + s.replace("\\", "\\\\").replace('"', '\\"') \
        .replace("$", "\\$") + '"'


def _set_of(name, kinds, comment):
    lines = ["    // " + comment,
             "    val %s: Set<String> = setOf(" % name]
    row = "        "
    for k in kinds:
        item = _kt_str(k) + ", "
        if len(row) + len(item) > 76:
            lines.append(row.rstrip())
            row = "        "
        row += item
    lines.append(row.rstrip().rstrip(",") + ")")
    return lines


def render(proto):
    consts = proto["constants"]
    kinds = proto["kinds"]
    confirm = [k["kind"] for k in kinds if k["confirm"] == "always"]
    read = [k["kind"] for k in kinds if k["read"]]
    content = [k["kind"] for k in kinds if k["content"]]
    all_kinds = [k["kind"] for k in kinds]
    lines = [
        "package com.xlm.aperiolite.core",
        "",
        "// 本文件由 tools/gen_pc_protocol.py 从 pc/protocol.json 生成，勿手改。",
        "// 改 kind/参数/确认/协议常量先改 pc/protocol.json，再跑生成脚本；",
        "// CI 的 tools/check_pc_protocol.py 校验本文件与 protocol.json 一致。",
        "object PcProtocol {",
        "    const val PROTOCOL_VERSION = %d" % proto["protocol"],
        "    const val LAN_PORT = %d" % consts["lan_port"],
        "    const val PAIR_CODE_LENGTH = %d" % consts["pair_code_length"],
        "    const val PAIR_CODE_MIN = %d" % consts["pair_code_min"],
        "    const val CLOUD_TEXT_MAX = %d" % consts["cloud_text_max"],
        "    const val P2P_TEXT_MAX = %d" % consts["p2p_text_max"],
        "    const val UDP_PAYLOAD_MAX = %d" % consts["udp_payload_max"],
        "    const val COMMAND_EXPIRE_MS = %dL"
        % consts["command_expire_ms"],
        "    const val REPLY_WAIT_MS = %dL" % consts["reply_wait_ms"],
        "    const val RESULT_MAX = %d" % consts["result_max"],
        "    const val BATCH_MAX = %d" % consts["batch_max"],
        "    const val LAN_AUTH_WINDOW_MS = %dL"
        % consts["lan_auth_window_ms"],
        "    const val LAN_AUTH_ITERATIONS = %d"
        % consts["lan_auth_iterations"],
        "    const val FILE_GET_MAX = %d" % proto["limits"]["file_get_max"],
        "",
    ]
    lines += _set_of("CONFIRM_KINDS", confirm,
                     "电脑端要求 confirmed=true 的 kind（%d 种）"
                     % len(confirm))
    lines.append("")
    lines += _set_of("READ_KINDS", read,
                     "只读 kind：疑问句问这些是正当查询，不拦（%d 种）"
                     % len(read))
    lines.append("")
    lines += _set_of("CONTENT_KINDS", content,
                     "内容型 kind：内容原样带入（%d 种）" % len(content))
    lines.append("")
    lines += _set_of("ALL_KINDS", all_kinds,
                     "全部 kind（%d 种）" % len(all_kinds))
    lines += ["",
              "    // kind -> text 参数形状（与电脑端 help 同源）",
              "    val TEXT_SHAPES: Map<String, String> = mapOf("]
    for k in kinds:
        lines.append("        %s to %s,"
                     % (_kt_str(k["kind"]), _kt_str(k["text"])))
    lines[-1] = lines[-1].rstrip(",") + ")"
    lines.append("}")
    return "\n".join(lines) + "\n"


def main():
    proto = json.loads(PROTOCOL_JSON.read_text(encoding="utf-8"))
    OUT.write_text(render(proto), encoding="utf-8")
    print("已生成 %s（%d 种 kind）" % (OUT, len(proto["kinds"])))
    return 0


if __name__ == "__main__":
    sys.exit(main())
