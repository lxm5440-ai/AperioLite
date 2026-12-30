# AP PC tool-call 参数容错回归：python test_gui_tools.py
import ap2_gui

args, missing, error = ap2_gui.normalize_tool_args(
    "file_read", '{"path":"C:/Users/test user/报告 final.pdf"}')
assert not error and not missing
assert args["path"] == "C:/Users/test user/报告 final.pdf", args

args, missing, error = ap2_gui.normalize_tool_args(
    "file_read", '{"文件路径":"C:/Users/test user/报告.pdf"}')
assert not error and not missing
assert args["path"] == "C:/Users/test user/报告.pdf", args

args, missing, error = ap2_gui.normalize_tool_args(
    "file_write", '{"path":"C:/tmp/a b.txt","content":"hello, world",}')
assert not error and not missing
assert args["content"] == "hello, world", args

args, missing, error = ap2_gui.normalize_tool_args(
    "file_write", '{"path":"a.txt","content":"  keep outer spaces  "}')
assert not error and not missing
assert args["content"] == "  keep outer spaces  ", args

args, missing, error = ap2_gui.normalize_tool_args("file_write", '{"path":"a.txt"}')
assert not error and missing == ["content"], (args, missing, error)

args, missing, error = ap2_gui.normalize_tool_args("web_search", "天气预报")
assert not error and not missing and args["q"] == "天气预报", (args, missing, error)


# PC 原生能力必须同时出现在模型工具表与真实分发器中，避免“模型会调用但电脑不执行”。
for name in ("process_list", "process_info", "window_list", "browser_open",
             "clipboard_get", "screenshot", "file_search"):
    assert any(x["function"]["name"] == name for x in ap2_gui.TOOLS), name
    assert name in ap2_gui.DISPATCH, name
assert ap2_gui.TOOL_GROUP["process_list"] == "system"
assert ap2_gui.TOOL_GROUP["file_search"] == "file"

print("test_gui_tools ok")


# 手机 PC 对话必须走电脑端模型代理，并独立持久化上下文；测试不触发真实模型请求。
import json
import tempfile
from pathlib import Path

_old_load_cfg = ap2_gui.load_cfg
_old_run_agent = ap2_gui.run_agent
_old_device_chats = ap2_gui.DEVICE_CHATS
try:
    with tempfile.TemporaryDirectory() as _tmp:
        ap2_gui.DEVICE_CHATS = Path(_tmp) / "device-chats.json"
        ap2_gui.load_cfg = lambda: {"api_key": "test-key"}
        _calls = []
        def _fake_agent(cfg, history, **kwargs):
            _calls.append(list(history))
            return "这是电脑端 AP 模型回复"
        ap2_gui.run_agent = _fake_agent
        _ok, _reply = ap2_gui.execute_device_chat("帮我看看电脑状态")
        assert _ok and _reply == "这是电脑端 AP 模型回复", (_ok, _reply)
        _saved = json.loads(ap2_gui.DEVICE_CHATS.read_text(encoding="utf-8"))
        assert _saved[-2]["role"] == "user"
        assert _saved[-2]["content"] == "帮我看看电脑状态"
        assert _saved[-1]["role"] == "assistant"
        assert _saved[-1]["content"] == _reply
        assert _calls and _calls[0][-1]["content"] == "帮我看看电脑状态"
finally:
    ap2_gui.load_cfg = _old_load_cfg
    ap2_gui.run_agent = _old_run_agent
    ap2_gui.DEVICE_CHATS = _old_device_chats



# 聊天气泡宽度必须随视口变化，并对异常/极窄视口保持安全下限。
assert ap2_gui.chat_bubble_max_width(900) == 560
assert ap2_gui.chat_bubble_max_width(508) == 398
assert ap2_gui.chat_bubble_max_width(200) == 240
assert ap2_gui.chat_bubble_max_width(None) == 240

