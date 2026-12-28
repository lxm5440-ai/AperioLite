#!/usr/bin/env python3
"""AP 稳定性门禁（2026-12-23 极致5步本地攒批，不构建）。

查五件事，存量走棘轮基线（tools/stability-baseline.json）：
只许降、不许升；新增违规直接失败。改基线必须显式跑
--write-baseline 并在提交说明里写清为什么（防悄悄放宽）。

1 日志门禁：空 catch、静默回退 catch（无 AppLog.swallowed/
  Log/throw 的短回退）、结果被丢弃的 runCatching 语句。
  字符串/注释先剥掉再查——JS 模板里的 catch(e){} 不是
  Kotlin 静默吞，不许误报（BrowserAutomation/CodePlugins
  共 5 处曾误报）。
2 唯一出口：工具直调 .run(ctx（应走 ToolPipeline/
  runToolSafely，内层包装至少 .safe().run）、裸 Thread/
  Executors/HandlerThread（应走 AppExecutors）、
  getSharedPreferences("lite") 在 Store 外直摸（存盘
  应走 Store；存量只许降）。
3 后台并发：SessionScope 清场注册数与 bind 接线数
  一并报告——注册了没接 bind 等于防串没生效，报告里
  明说，不假装已防（接线在 MainActivity，属并行批）。
4 翻车回放：docs/stability-2026-12-23.md 清单存在性
  与条目数下限（清单被删/缩水即失败）。
5 拆巨型/锁版本：>2500 行文件名单与行数棘轮（新巨型
  或单文件涨超基线 5% 失败）；依赖/插件/SDK/CI 的
  Gradle+Java 版本与基线锁逐项对账，动态版本
  （+/latest）一律失败，无版本号依赖必须在 BOM
  托管白名单内；update.json 版本不许高于 app 版本
  （低于是攒批未发，报告明说不失败）。

用法：
  python3 tools/check_stability.py            # 门禁，失败退 1
  python3 tools/check_stability.py --report   # 只报数不失败
  python3 tools/check_stability.py --write-baseline
"""
import bisect
import json
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
MAIN = ROOT / "app/src/main/java/com/xlm/aperiolite"
BASELINE = ROOT / "tools/stability-baseline.json"
GIANT_LINES = 2500
GIANT_GROWTH = 1.05

# BOM 托管、无版本号合法的依赖（版本由 compose-bom 锁）
BOM_MANAGED = {
    "androidx.compose.material3:material3",
    "androidx.compose.ui:ui",
    "androidx.compose.ui:ui-test-junit4",
}
# 空 catch 合法处：日志层自身失败无处可记（AppLog.swallowed）
EMPTY_CATCH_ALLOWED_FILES = {"core/AppLog.kt"}
# .run(ctx 合法处：SafeTool 本体就是唯一内层出口
DIRECT_RUN_ALLOWED_FILES = {"tools/Tools.kt"}


def strip_code(text: str) -> str:
    """剥字符串/字符/注释，保留换行与长度量级，防误报。"""
    out = []
    i, n = 0, len(text)
    while i < n:
        if text.startswith('"""', i):
            j = text.find('"""', i + 3)
            j = n if j < 0 else j + 3
            out.append("".join("\n" if c == "\n" else " "
                               for c in text[i:j]))
            i = j
        elif text.startswith("//", i):
            j = text.find("\n", i)
            j = n if j < 0 else j
            out.append(" " * (j - i))
            i = j
        elif text.startswith("/*", i):
            depth, j = 1, i + 2
            while j < n and depth:
                if text.startswith("/*", j):
                    depth += 1
                    j += 2
                elif text.startswith("*/", j):
                    depth -= 1
                    j += 2
                else:
                    j += 1
            out.append("".join("\n" if c == "\n" else " "
                               for c in text[i:j]))
            i = j
        elif text[i] in "\"'":
            quote, j = text[i], i + 1
            while j < n:
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == quote or text[j] == "\n":
                    j += 1
                    break
                j += 1
            out.append(" " * (j - i))
            i = j
        else:
            out.append(text[i])
            i += 1
    return "".join(out)


def balanced(text: str, start: int) -> int:
    """start 处 '{' 的配对 '}' 下标，找不到返回 -1。"""
    depth = 0
    for i in range(start, len(text)):
        if text[i] == "{":
            depth += 1
        elif text[i] == "}":
            depth -= 1
            if depth == 0:
                return i
    return -1


def scan_sources():
    counts = {"emptyCatch": 0, "silentCatch": 0,
              "discardedRunCatching": 0, "directToolRun": 0,
              "bareThread": 0, "litePrefsOutsideStore": 0}
    hits = {k: [] for k in counts}
    giants = {}
    session_registers = session_binds = 0
    for path in sorted(MAIN.rglob("*.kt")):
        rel = path.relative_to(MAIN).as_posix()
        raw = path.read_text(encoding="utf-8", errors="ignore")
        lines = raw.count("\n") + 1
        if lines > GIANT_LINES:
            giants[rel] = lines
        code = strip_code(raw)

        newlines = [i for i, c in enumerate(code) if c == "\n"]

        def line_of(pos):
            return bisect.bisect_left(newlines, pos) + 1

        for m in re.finditer(r"catch\s*\([^)]*\)\s*\{", code):
            end = balanced(code, m.end() - 1)
            if end < 0:
                continue
            body = code[m.end():end].strip()
            if not body:
                if rel not in EMPTY_CATCH_ALLOWED_FILES:
                    counts["emptyCatch"] += 1
                    hits["emptyCatch"].append(
                        f"{rel}:{line_of(m.start())}")
            elif (len(body) < 90 and "swallowed" not in body
                    and "Log." not in body
                    and "throw" not in body
                    and "AppLog" not in body):
                counts["silentCatch"] += 1
                hits["silentCatch"].append(
                    f"{rel}:{line_of(m.start())} {body[:40]!r}")
        for m in re.finditer(r"runCatching\s*\{", code):
            end = balanced(code, m.end() - 1)
            if end < 0:
                continue
            after = code[end + 1:end + 40].lstrip()
            before = code[max(0, m.start() - 60):m.start()]
            chained = after.startswith(".")
            used = re.search(
                r"(=|return|\(|,|:|->|\bby\b|\?\.|&&|\|\|)\s*$",
                before.rstrip("\n ").rstrip())
            # 表达式位置（赋值/返回/参数/链式）不算丢弃；
            # 独立语句且无 .onFailure 等链才算静默丢弃
            if not chained and not used:
                counts["discardedRunCatching"] += 1
                hits["discardedRunCatching"].append(
                    f"{rel}:{line_of(m.start())}")
        if rel not in DIRECT_RUN_ALLOWED_FILES:
            # 引擎类（TerminalEngine/ScriptEngine）不是 Tool，
            # 其闸门在工具层上游，不计直调；Tool 实例直调才计
            for m in re.finditer(
                    r"\b(\w+)(?:\(\))?\.run\(\s*ctx\b", code):
                if (m.group(1).endswith("Engine") or
                        m.group(1) in {"safe", "super"}):
                    continue
                if code[max(0, m.start() - 8):m.start()] \
                        .endswith(".safe()"):
                    continue
                counts["directToolRun"] += 1
                hits["directToolRun"].append(
                    f"{rel}:{line_of(m.start())}")
        if rel != "core/AppExecutors.kt":
            for m in re.finditer(
                    r"\bThread\s*\(|\bExecutors\.|"
                    r"\bHandlerThread\s*\(", code):
                counts["bareThread"] += 1
                hits["bareThread"].append(
                    f"{rel}:{line_of(m.start())}")
        if rel != "data/Store.kt":
            for m in re.finditer(
                    r'getSharedPreferences\(\s*"lite"', raw):
                counts["litePrefsOutsideStore"] += 1
                hits["litePrefsOutsideStore"].append(
                    f"{rel}:{line_of(m.start())}")
        session_registers += len(re.findall(
            r"SessionScope\.register\(", code))
        if rel != "core/SessionScope.kt":
            session_binds += len(re.findall(
                r"SessionScope\.bind\(", code))
    return counts, hits, giants, session_registers, session_binds


def version_lock():
    app = (ROOT / "app/build.gradle.kts").read_text(
        encoding="utf-8")
    root_g = (ROOT / "build.gradle.kts").read_text(
        encoding="utf-8")
    ci = (ROOT / ".github/workflows/build.yml").read_text(
        encoding="utf-8")
    lock = {}
    for key in ("compileSdk", "minSdk", "targetSdk",
                "versionCode"):
        m = re.search(rf"{key}\s*=\s*(\d+)", app)
        lock[key] = int(m.group(1)) if m else None
    m = re.search(r'versionName\s*=\s*"([^"]+)"', app)
    lock["versionName"] = m.group(1) if m else None
    lock["plugins"] = dict(re.findall(
        r'id\("([^"]+)"\) version "([^"]+)"', root_g))
    deps = {}
    dynamic, unversioned = [], []
    for m in re.finditer(
            r'(implementation|runtimeOnly|testImplementation)'
            r'\(\s*(?:platform\()?"([^"]+)"', app):
        coord = m.group(2)
        parts = coord.split(":")
        if len(parts) >= 3:
            deps[":".join(parts[:2])] = parts[2]
            if "+" in parts[2] or "latest" in parts[2]:
                dynamic.append(coord)
        elif coord not in BOM_MANAGED:
            unversioned.append(coord)
        else:
            deps[coord] = "(bom)"
    lock["dependencies"] = deps
    m = re.search(r"gradle-version:\s*'([^']+)'", ci)
    lock["ciGradle"] = m.group(1) if m else None
    m = re.search(r"java-version:\s*'([^']+)'", ci)
    lock["ciJava"] = m.group(1) if m else None
    update = json.loads((ROOT / "update.json").read_text(
        encoding="utf-8"))
    lock["updateJsonVersionCode"] = update.get("versionCode")
    return lock, dynamic, unversioned


def replay_checklist_items():
    doc = ROOT / "docs/stability-2026-12-23.md"
    if not doc.is_file():
        return 0
    return len(re.findall(r"^- \[ \]",
                          doc.read_text(encoding="utf-8"),
                          flags=re.M))


def collect():
    counts, hits, giants, reg, bind = scan_sources()
    lock, dynamic, unversioned = version_lock()
    return {
        "counts": counts, "hits": hits, "giants": giants,
        "sessionRegisters": reg, "sessionBinds": bind,
        "lock": lock, "dynamic": dynamic,
        "unversioned": unversioned,
        "replayItems": replay_checklist_items(),
    }


def baseline_of(cur):
    return {
        "counts": cur["counts"],
        "giants": cur["giants"],
        "lock": {k: v for k, v in cur["lock"].items()
                 if k not in ("versionCode", "versionName",
                              "updateJsonVersionCode")},
        "minReplayItems": cur["replayItems"],
    }


def main() -> int:
    cur = collect()
    if "--write-baseline" in sys.argv:
        BASELINE.write_text(json.dumps(
            baseline_of(cur), ensure_ascii=False, indent=1)
            + "\n", encoding="utf-8")
        print(f"基线已写 {BASELINE.relative_to(ROOT)}")
        return 0
    print("== 稳定性门禁实测 ==")
    for k, v in cur["counts"].items():
        print(f"  {k}: {v}")
    print(f"  SessionScope 注册清场 {cur['sessionRegisters']} 处，"
          f"bind 接线 {cur['sessionBinds']} 处"
          + ("（未接线：防串未生效，待并行批接 MainActivity）"
             if cur["sessionBinds"] == 0 else ""))
    print(f"  巨型文件(>{GIANT_LINES}行) {len(cur['giants'])} 个："
          + "，".join(f"{k} {v}" for k, v in
                      sorted(cur["giants"].items(),
                             key=lambda x: -x[1])))
    lk = cur["lock"]
    print(f"  版本 {lk['versionName']}+{lk['versionCode']}，"
          f"update.json {lk['updateJsonVersionCode']}"
          + ("（攒批未发，正常）"
             if (lk["updateJsonVersionCode"] or 0)
             < (lk["versionCode"] or 0) else ""))
    print(f"  翻车回放清单 {cur['replayItems']} 项")
    if "--report" in sys.argv:
        for k, v in cur["hits"].items():
            for h in v[:15]:
                print(f"    [{k}] {h}")
        return 0
    if not BASELINE.is_file():
        print("缺基线：先跑 --write-baseline 并人工核对数字")
        return 1
    base = json.loads(BASELINE.read_text(encoding="utf-8"))
    fails = []
    for k, v in cur["counts"].items():
        if v > base["counts"].get(k, 0):
            fails.append(
                f"{k} {base['counts'].get(k, 0)}->{v} 新增违规："
                + "，".join(cur["hits"][k][:10]))
    for rel, lines in cur["giants"].items():
        old = base["giants"].get(rel)
        if old is None:
            fails.append(f"新巨型文件 {rel} {lines} 行")
        elif lines > old * GIANT_GROWTH:
            fails.append(
                f"巨型文件涨超5% {rel} {old}->{lines}")
    cur_lock = baseline_of(cur)["lock"]
    if cur_lock != base["lock"]:
        for k in sorted(set(cur_lock) | set(base["lock"])):
            if cur_lock.get(k) != base["lock"].get(k):
                fails.append(
                    f"版本锁漂移 {k}: 基线 {base['lock'].get(k)}"
                    f" 现 {cur_lock.get(k)}"
                    "（有意升级须改基线并说明）")
    if cur["dynamic"]:
        fails.append(f"动态版本依赖 {cur['dynamic']}")
    if cur["unversioned"]:
        fails.append(
            f"无版本号且非BOM托管依赖 {cur['unversioned']}")
    if cur["replayItems"] < base.get("minReplayItems", 0):
        fails.append(
            f"翻车回放清单缩水 {base.get('minReplayItems')}"
            f"->{cur['replayItems']}")
    if (lk["updateJsonVersionCode"] or 0) > \
            (lk["versionCode"] or 0):
        fails.append("update.json 版本高于 app 版本，"
                     "更新检查会误报/降级")
    if fails:
        print("门禁失败：")
        for f in fails:
            print("  ✗ " + f)
        return 1
    print("门禁通过（存量未增、版本未漂移）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
