#!/usr/bin/env python3
# AP 手机↔电脑跨端协议加载：唯一真源是同目录 protocol.json。
# 改 kind/参数形状/确认要求/协议常量只改 protocol.json：
# - 电脑端运行时读它（本模块），不许在 ap2_pc.py 再抄一份表；
# - 手机端 PcProtocol.kt 由 tools/gen_pc_protocol.py 从它生成；
# - CI 跑 tools/check_pc_protocol.py 校验两端 kind/参数/确认一致。
# 找不到/读不懂 protocol.json 直接报错停下，不拿旧表凑合
# （确认表错了比起不来更危险：该确认的没确认）。
import json
import os
import sys


def _protocol_path():
    env = os.environ.get("AP2_PROTOCOL_JSON")
    if env:
        return env
    here = os.path.dirname(os.path.abspath(__file__))
    candidates = []
    # PyInstaller 打包：--add-data "protocol.json;." 解到 _MEIPASS
    meipass = getattr(sys, "_MEIPASS", "")
    if meipass:
        candidates.append(os.path.join(meipass, "protocol.json"))
    candidates.append(os.path.join(here, "protocol.json"))
    if getattr(sys, "frozen", False):
        candidates.append(os.path.join(
            os.path.dirname(os.path.abspath(sys.executable)),
            "protocol.json"))
    for path in candidates:
        if os.path.isfile(path):
            return path
    raise RuntimeError(
        "缺 protocol.json（找过：%s）。电脑端要整包更新，"
        "ap2_pc.py 和 protocol.json、ap2_protocol.py、"
        "ap2_handlers.py、ap2_transport.py 必须同目录，"
        "只拷单个 ap2_pc.py 用不了。" % "、".join(candidates))


def _load():
    path = _protocol_path()
    try:
        with open(path, encoding="utf-8") as f:
            data = json.load(f)
    except Exception as e:
        raise RuntimeError("protocol.json 读不懂（%s）：%s，"
                           "整包更新电脑端后再试" % (path, e))
    kinds = data.get("kinds") or []
    names = [k.get("kind") for k in kinds]
    if (not kinds or len(set(names)) != len(names)
            or not data.get("constants") or not data.get("limits")):
        raise RuntimeError("protocol.json 内容不完整（%s），"
                           "整包更新电脑端后再试" % path)
    return data


PROTOCOL = _load()
PROTOCOL_VERSION = PROTOCOL["protocol"]
CONSTANTS = PROTOCOL["constants"]
LIMITS = PROTOCOL["limits"]
KINDS = PROTOCOL["kinds"]
KIND_NAMES = [k["kind"] for k in KINDS]
KIND_MAP = {k["kind"]: k for k in KINDS}
# 无条件要 confirmed=True 的 kind -> 确认文案（手机端同表，CI 盯防）
CONFIRM_REQUIRED = {k["kind"]: k["confirm_label"] for k in KINDS
                    if k["confirm"] == "always"}
# shell 危险词：命中且未确认直接拒绝（子串匹配，宁可多确认不可漏）
DANGEROUS = list(PROTOCOL["dangerous_shell_words"])
READ_KINDS = {k["kind"] for k in KINDS if k["read"]}
CONTENT_KINDS = {k["kind"] for k in KINDS if k["content"]}


def _cap_ok(cond, platform_name, which, has_module, backlight):
    """一条 capability 条件是否满足。cond 是 protocol.json 里的写法：
    "windows"/"macos"/"linux"、{"platform":..,"tool_any":[..]}、
    {"tool_any":[..]}、{"module":..}、{"platform":..,"backlight":true}。"""
    if isinstance(cond, str):
        return platform_name == cond
    if "platform" in cond and platform_name != cond["platform"]:
        return False
    if "tool_any" in cond:
        return any(which(t) for t in cond["tool_any"])
    if "module" in cond:
        return bool(has_module(cond["module"]))
    if cond.get("backlight"):
        return bool(backlight())
    return "platform" in cond


def capabilities_for(platform_name, which, has_module, backlight):
    """按 protocol.json 的 capability 条件算本机能力清单。
    探针由调用方给（which=shutil.which 等），方便单测假造
    Windows/Linux 环境对账，不真改系统。"""
    caps = []
    for entry in KINDS:
        cap = entry["capability"]
        if cap == "always":
            caps.append(entry["kind"])
        elif isinstance(cap, dict) and "any" in cap:
            if any(_cap_ok(c, platform_name, which, has_module,
                           backlight) for c in cap["any"]):
                caps.append(entry["kind"])
        elif _cap_ok(cap, platform_name, which, has_module, backlight):
            caps.append(entry["kind"])
    return sorted(caps)


def help_text():
    """help 命令的简表：由 protocol.json 生成，* = 需在 AP 确认。
    以前手写一份 HELP_TEXT 与 kind 表各改各的，漏写新 kind
    靠测试抓；现在生成，不会漏。"""
    lines = ["可用命令（kind=text格式，*需在AP确认）："]
    for entry in KINDS:
        mark = "*" if entry["confirm"] == "always" else ""
        note = ""
        if entry["confirm"] == "dangerous":
            note = "（危险词需确认）"
        elif entry["confirm"] == "per-item":
            note = "（逐件过确认闸门）"
        if entry["text_req"] == "none":
            lines.append("%s%s%s" % (mark, entry["kind"], note))
        else:
            lines.append("%s%s=%s%s" % (mark, entry["kind"],
                                        entry["text"], note))
    return "\n".join(lines)


HELP_TEXT = help_text()


class CoreProxy:
    """拆分后的子模块（ap2_handlers/ap2_transport）回查主模块
    ap2_pc 的动态代理：core.IS_WIN、core.run_cmd、core.CFG 等
    每次都读主模块当前值。

    为什么不直接 import ap2_pc：双击/命令行跑 `python ap2_pc.py`
    时主模块叫 __main__，再 import ap2_pc 会把文件执行第二遍、
    全局状态（CFG/SECRET）分成两份。代理按名字找已加载的那份：
    先 ap2_pc（被 import 时），再 __main__（直接运行时）。
    单测 mock.patch.object(ap2_pc, "IS_WIN", ...) 也靠动态回查
    才对子模块生效，与拆分前行为一致。"""

    def _resolve(self):
        mod = sys.modules.get("ap2_pc")
        if mod is not None and hasattr(mod, "execute"):
            return mod
        main = sys.modules.get("__main__")
        if main is not None and hasattr(main, "execute"):
            return main
        import ap2_pc
        return ap2_pc

    def __getattr__(self, name):
        return getattr(self._resolve(), name)

    def __setattr__(self, name, value):
        setattr(self._resolve(), name, value)
