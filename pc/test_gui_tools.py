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
