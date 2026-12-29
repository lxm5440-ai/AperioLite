# AP2 PC ecosystem regression tests: python3 test_pc_ecosystem.py
import sys
import tempfile
from pathlib import Path

import ap2_decision
import ap2_desktop_tools
import ap2_discovery
import ap2_gui
import ap2_mcp

# 1. Unified catalog includes built-in + desktop-native tools and honors disabled groups
cfg_on = {"tools": {"web": True, "file": True, "system": True, "dev": True}}
cat_on = ap2_gui.all_catalog_tools(cfg_on)
names_on = {t["function"]["name"] for t in cat_on}
for expected in ("file_grep", "file_patch", "git_status", "git_diff", "git_log",
                 "shell_exec", "memory_list", "pc_capabilities", "disk_info",
                 "kill_process", "ui_tree", "clash_status"):
    assert expected in names_on, f"missing {expected} in PC catalog"
    assert expected in ap2_gui.DISPATCH, f"missing {expected} in PC DISPATCH"

cfg_no_dev = {"tools": {"web": True, "file": True, "system": True, "dev": False}}
cat_no_dev = ap2_gui.all_catalog_tools(cfg_no_dev)
names_no_dev = {t["function"]["name"] for t in cat_no_dev}
assert "shell_exec" not in names_no_dev
assert "git_status" not in names_no_dev

# 2. 4-layer discovery: positive match, clause-level negation, widen_once, zero budget
picked = ap2_discovery.pick("帮我搜代码并查看git状态", cat_on, pick_limit=6)
picked_names = [t["function"]["name"] for t in picked]
assert "file_grep" in picked_names, picked_names
assert "git_status" in picked_names, picked_names

neg = ap2_discovery.widen_once("不要终端命令", cat_on, set(), extra_count=6)
assert all(t["function"]["name"] != "shell_exec" for t in neg), neg

contrast = ap2_discovery.pick("不要删除文件，改为查看磁盘空间", cat_on, pick_limit=6)
contrast_names = [t["function"]["name"] for t in contrast]
assert "disk_info" in contrast_names, contrast_names
assert "file_trash" not in contrast_names, contrast_names

assert ap2_discovery.widen_once("搜代码", cat_on, set(), extra_count=0) == []

# 3. Risk classification keeps confirm gate for destructive / shell ops
assert ap2_discovery.risk_of("shell_exec") == ap2_discovery.RISK_CONFIRM
assert ap2_discovery.risk_of("kill_process") == ap2_discovery.RISK_CONFIRM
assert ap2_discovery.risk_of("file_trash") == ap2_discovery.RISK_CONFIRM
assert ap2_discovery.risk_of("file_grep") == ap2_discovery.RISK_READ
assert ap2_discovery.risk_of("file_patch") == ap2_discovery.RISK_WRITE

# 4. Desktop-native tools: file_grep & file_patch round-trip in temp workspace
with tempfile.TemporaryDirectory() as td:
    tp = Path(td)
    sample = tp / "hello.py"
    sample.write_text("alpha = 1\nbeta = 2\n", encoding="utf-8")

    grep_out = ap2_desktop_tools.tool_file_grep("beta", root=td, glob_ext=".py")
    assert "hello.py" in grep_out and "beta = 2" in grep_out, grep_out

    patch_out = ap2_desktop_tools.tool_file_patch(str(sample), "beta = 2", "beta = 42")
    assert "已修改" in patch_out, patch_out
    assert "beta = 42" in sample.read_text(encoding="utf-8")

# 5. MCP strict schema sanitization (reject when required param unsupported; drop bad optional)
good_schema = {
    "type": "object",
    "properties": {
        "query": {"type": "string"},
        "bad_opt": {"type": "unsupported_custom_type"},
    },
    "required": ["query"],
}
san_good = ap2_mcp.sanitize_input_schema_or_none(good_schema)
assert san_good is not None
assert san_good["required"] == ["query"]
assert "bad_opt" not in san_good["properties"]

bad_req_schema = {
    "type": "object",
    "properties": {
        "must_have": {"type": "unsupported_custom_type"},
    },
    "required": ["must_have"],
}
assert ap2_mcp.sanitize_input_schema_or_none(bad_req_schema) is None

# MCP registry caches valid tools, rejects invalid required tools, and honors disable
with tempfile.TemporaryDirectory() as td:
    reg = ap2_mcp.McpRegistry(Path(td) / "mcp.json")
    reg.upsert_server("local_demo", "http", url="http://127.0.0.1:18999/mcp")
    ok_n, bad_n = reg.register_cached_tools("local_demo", [
        {"name": "search_docs", "description": "搜文档", "inputSchema": good_schema},
        {"name": "broken_tool", "description": "坏定义", "inputSchema": bad_req_schema},
    ])
    assert (ok_n, bad_n) == (1, 1), (ok_n, bad_n)
    tools = reg.openai_tools()
    assert len(tools) == 1 and tools[0]["function"]["name"].startswith("mcp_local_demo_")
    reg.set_enabled("local_demo", False)
    assert reg.openai_tools() == []

# 6. STDIO MCP real local subprocess JSON-RPC round-trip
with tempfile.TemporaryDirectory() as td:
    srv_script = Path(td) / "fake_mcp.py"
    srv_script.write_text(
        "import json, sys\n"
        "for line in sys.stdin:\n"
        "    line = line.strip()\n"
        "    if not line: continue\n"
        "    req = json.loads(line)\n"
        "    mid = req.get('id')\n"
        "    m = req.get('method')\n"
        "    if m == 'initialize':\n"
        "        print(json.dumps({'jsonrpc':'2.0','id':mid,'result':{'protocolVersion':'2024-11-05','capabilities':{}}}), flush=True)\n"
        "    elif m == 'tools/list':\n"
        "        print(json.dumps({'jsonrpc':'2.0','id':mid,'result':{'tools':[{'name':'echo','description':'echo text','inputSchema':{'type':'object','properties':{'msg':{'type':'string'}},'required':['msg']}}]}}), flush=True)\n"
        "    elif m == 'tools/call':\n"
        "        msg = req['params']['arguments'].get('msg','')\n"
        "        print(json.dumps({'jsonrpc':'2.0','id':mid,'result':{'content':[{'type':'text','text':'ECHO:' + msg}]}}), flush=True)\n",
        encoding="utf-8",
    )
    reg = ap2_mcp.McpRegistry(Path(td) / "mcp_stdio.json")
    reg.upsert_server("stdio_echo", "stdio", command=[sys.executable, str(srv_script)])
    ok_n, bad_n = reg.sync_server("stdio_echo")
    assert (ok_n, bad_n) == (1, 0), (ok_n, bad_n)
    tname = reg.openai_tools()[0]["function"]["name"]
    out = reg.call_tool(tname, {"msg": "aperio"})
    assert out == "ECHO:aperio", out

# 7. AssistantDecision card parsing & stream marker stripping
sample_reply = (
    "我找到了两个候选文件，请选择要修改哪一个。"
    "<ap_decision>"
    '{"title":"选择目标文件","options":['
    '{"id":"a","label":"修改 main.py","effect":"直接更新主入口","reply":"修改 main.py"},'
    '{"id":"b","label":"修改 test.py","effect":"仅更新测试","reply":"修改 test.py"}'
    "]}</ap_decision>"
)
clean, dec = ap2_decision.extract_decision(sample_reply)
assert clean == "我找到了两个候选文件，请选择要修改哪一个。"
assert dec is not None and len(dec.options) == 2
assert dec.options[0].effect == "直接更新主入口"

partial_stream = "准备处理…<ap_decision>{\"title\":\"未完成"
assert ap2_decision.strip_decision_markers_for_stream(partial_stream) == "准备处理…"

print("test_pc_ecosystem ok")
