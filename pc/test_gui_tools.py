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

print("test_gui_tools ok")
