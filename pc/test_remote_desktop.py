# AP2 PC-to-PC & Mobile reusable remote desktop tests: python3 test_remote_desktop.py
import json
import math
import threading
import urllib.error
import urllib.request
from unittest import mock

import ap2_gui
import ap2_pc
import ap2_remote_desktop
import ap2_transport

# 1. PhoneLink port must NOT conflict with LanServer (8765)
assert ap2_gui.PAIR_PORT == 18766
assert ap2_gui.PAIR_PORT != ap2_pc.LAN_PORT

# 2. Coordinate mapping & clamping
assert ap2_remote_desktop.map_normalized_to_pixel(0.0, 0.0, 1920, 1080) == (0, 0)
assert ap2_remote_desktop.map_normalized_to_pixel(1.0, 1.0, 1920, 1080) == (1919, 1079)
assert ap2_remote_desktop.map_normalized_to_pixel(0.5, 0.5, 1001, 501) == (500, 250)
assert ap2_remote_desktop.map_normalized_to_pixel(-0.2, 1.5, 100, 100) == (0, 99)
try:
    ap2_remote_desktop.map_normalized_to_pixel(math.nan, 0.5, 100, 100)
    raise AssertionError("NaN should raise ValueError")
except ValueError:
    pass

# 3. Input event -> ap2_pc.execute (kind, text)
assert ap2_remote_desktop.format_input_command(
    {"type": "click", "x": 0.5, "y": 0.5}, 1001, 1001
) == ("mouse", "click 500 500")
assert ap2_remote_desktop.format_input_command(
    {"type": "click", "x": 0.0, "y": 1.0, "button": "right"}, 100, 200
) == ("mouse", "right-click 0 199")
assert ap2_remote_desktop.format_input_command(
    {"type": "click", "x": 0.5, "y": 0.5, "double": True}, 101, 101
) == ("mouse", "double-click 50 50")
assert ap2_remote_desktop.format_input_command(
    {"type": "drag", "x1": 0.0, "y1": 0.0, "x2": 1.0, "y2": 1.0}, 100, 100
) == ("mouse", "drag 0 0 99 99")
assert ap2_remote_desktop.format_input_command(
    {"type": "scroll", "x": 0.5, "y": 0.5, "delta": -3}, 101, 101
) == ("mouse", "scroll -3 50 50")
assert ap2_remote_desktop.format_input_command(
    {"type": "key", "key": "ctrl+c"}, 100, 100
) == ("key", "ctrl+c")
assert ap2_remote_desktop.format_input_command(
    {"type": "text", "text": "hello 世界"}, 100, 100
) == ("type-text", "hello 世界")

# 4. MJPEG multipart stream parser (split across arbitrary byte boundaries)
f1 = b"\xff\xd8FRAME1\xff\xd9"
f2 = b"\xff\xd8FRAME2_LONGER\xff\xd9"
raw_stream = (
    b"--ap2frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + str(len(f1)).encode() + b"\r\n\r\n" + f1 + b"\r\n"
    b"--ap2frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + str(len(f2)).encode() + b"\r\n\r\n" + f2 + b"\r\n"
    b"--ap2frame--\r\n"
)
chunks = [raw_stream[i:i + 7] for i in range(0, len(raw_stream), 7)]
parsed = list(ap2_remote_desktop.parse_mjpeg_chunks(iter(chunks)))
assert parsed == [f1, f2], parsed

# 5. Live loopback HMAC-v1 HTTP end-to-end test for /screen/meta & /input
old_pair = ap2_pc.CFG.get("pair_code")
old_view = ap2_pc.CFG.get("allow_screen_view")
old_ctrl = ap2_pc.CFG.get("allow_phone_control")
ap2_pc.CFG["pair_code"] = "TESTPAIR12345678"
ap2_pc.CFG["allow_screen_view"] = True
ap2_pc.CFG["allow_phone_control"] = True

captured_cmds = []
def fake_execute(kind, text, confirmed=False):
    captured_cmds.append((kind, text, confirmed))
    return True, f"ok:{kind}:{text}"

server = ap2_transport.LanServer(("127.0.0.1", 0), ap2_transport.LanHandler)
port = server.server_address[1]
t = threading.Thread(target=server.serve_forever, daemon=True)
t.start()

try:
    bad_client = ap2_remote_desktop.RemoteDesktopClient(f"127.0.0.1:{port}", "WRONG_CODE_00000")
    try:
        bad_client.send_input({"type": "click", "x": 0.5, "y": 0.5, "width": 1000, "height": 500})
        raise AssertionError("Wrong pair code must be rejected")
    except urllib.error.HTTPError as e:
        assert e.code in (401, 403), e.code

    good_client = ap2_remote_desktop.RemoteDesktopClient(f"127.0.0.1:{port}", "TESTPAIR12345678")
    with mock.patch.object(ap2_pc, "execute", side_effect=fake_execute):
        res = good_client.send_input({
            "type": "click", "x": 0.5, "y": 0.5, "width": 1001, "height": 501
        })
        assert res["ok"] is True and res["kind"] == "mouse", res
        assert captured_cmds == [("mouse", "click 500 250", False)], captured_cmds

    # A command must be recorded once with its real execution receipt.
    import os
    import tempfile
    old_data_dir = ap2_pc.DATA_DIR
    with tempfile.TemporaryDirectory() as temp_data:
        ap2_pc.DATA_DIR = temp_data
        command_id = "pc-chat-test-0001"
        command_body = json.dumps({
            "kind": "app-open", "text": "notepad",
            "confirmed": False, "requestId": command_id
        }).encode("utf-8")
        command_path = "/command"
        command_headers = ap2_transport._lan_headers(
            "TESTPAIR12345678", "POST", command_path, body=command_body)
        command_req = urllib.request.Request(
            f"http://127.0.0.1:{port}{command_path}",
            data=command_body, headers=command_headers, method="POST")
        with mock.patch.object(ap2_pc, "execute", return_value=(True, "记事本已打开")):
            with urllib.request.urlopen(command_req, timeout=10) as response:
                command_result = json.loads(response.read().decode("utf-8"))
            assert command_result["ok"] is True, command_result
        rows = ap2_transport.device_chat_history()
        assert len(rows) == 1 and rows[0]["requestId"] == command_id, rows
        assert rows[0]["ok"] is True and rows[0]["result"] == "记事本已打开", rows
        # Retry with the same request ID reuses the cached receipt, no duplicate chat row.
        replay_headers = ap2_transport._lan_headers(
            "TESTPAIR12345678", "POST", command_path, body=command_body)
        replay_req = urllib.request.Request(
            f"http://127.0.0.1:{port}{command_path}",
            data=command_body, headers=replay_headers, method="POST")
        with mock.patch.object(ap2_pc, "execute", side_effect=AssertionError("must not execute twice")):
            with urllib.request.urlopen(replay_req, timeout=10) as response:
                replay_result = json.loads(response.read().decode("utf-8"))
        assert replay_result["ok"] is True, replay_result
        assert len(ap2_transport.device_chat_history()) == 1

        # Natural-language device chat must invoke the PC AP agent, never shell dispatch.
        agent_body = json.dumps({
            "kind": "agent-chat", "text": "帮我总结一下电脑当前状态",
            "confirmed": False, "requestId": "pc-agent-chat-0001"
        }).encode("utf-8")
        agent_headers = ap2_transport._lan_headers(
            "TESTPAIR12345678", "POST", command_path, body=agent_body)
        agent_req = urllib.request.Request(
            f"http://127.0.0.1:{port}{command_path}",
            data=agent_body, headers=agent_headers, method="POST")
        with mock.patch.object(ap2_gui, "execute_device_chat",
                               return_value=(True, "电脑当前运行正常。")) as agent_call, \
             mock.patch.object(ap2_pc, "execute",
                               side_effect=AssertionError("agent chat must not run as shell")):
            with urllib.request.urlopen(agent_req, timeout=10) as response:
                agent_result = json.loads(response.read().decode("utf-8"))
        assert agent_result["ok"] is True
        assert agent_result["result"] == "电脑当前运行正常。"
        agent_call.assert_called_once_with(
            "帮我总结一下电脑当前状态",
            request_id="pc-agent-chat-0001")
        rows = ap2_transport.device_chat_history()
        assert len(rows) == 2 and rows[-1]["requestId"] == "pc-agent-chat-0001", rows
        assert rows[-1]["ok"] is True and rows[-1]["result"] == "电脑当前运行正常。", rows

        # Cloud agent chat runs in a worker and always publishes a bounded final receipt.
        cloud_item = {
            "id": "cloud-agent-chat-0001", "type": "pc",
            "kind": "agent-chat", "status": "处理中",
            "result": "电脑 AP 正在处理对话，请稍候"
        }
        with mock.patch.object(ap2_pc, "fetch_queue",
                               return_value=([cloud_item], "test-sha")):
            with mock.patch.object(ap2_pc, "push_queue") as cloud_push:
                with mock.patch.object(
                        ap2_gui, "execute_device_chat",
                        return_value=(True, "长回复" * (ap2_pc.RESULT_MAX + 500))) as cloud_agent:
                    ap2_pc._run_cloud_agent_chat(
                        "cloud-agent-chat-0001", "帮我处理一个长任务")
        cloud_agent.assert_called_once_with(
            "帮我处理一个长任务", request_id="cloud-agent-chat-0001")
        published = cloud_push.call_args.args[0][0]
        assert published["status"] == "已执行", published
        assert len(published["result"]) <= ap2_pc.RESULT_MAX, len(published["result"])
        assert "结果太长已截断" in published["result"], published["result"][-120:]

        stopped_item = {
            "id": "cloud-agent-chat-stopped", "type": "pc",
            "kind": "agent-chat", "status": "处理中", "result": ""
        }
        with mock.patch.object(ap2_pc, "fetch_queue",
                               return_value=([stopped_item], "test-sha")):
            with mock.patch.object(ap2_pc, "push_queue") as stopped_push:
                with mock.patch.object(
                        ap2_gui, "execute_device_chat",
                        return_value=(False, "已停止后续模型步骤")):
                    ap2_pc._run_cloud_agent_chat(
                        "cloud-agent-chat-stopped", "停止中的任务")
        stopped_receipt = stopped_push.call_args.args[0][0]
        assert stopped_receipt["status"] == "已停止", stopped_receipt

        # Legacy port 18766 no longer accepts a whole-memory /sync overwrite.
        with open(ap2_gui.__file__, "r", encoding="utf-8") as source_file:
            gui_source = source_file.read()
        phone_link_start = gui_source.index("class PhoneLink:")
        next_class = gui_source.find("\nclass ", phone_link_start + 1)
        phone_link_source = gui_source[phone_link_start:
            next_class if next_class >= 0 else len(gui_source)]
        assert 'self.path == "/sync"' not in phone_link_source
        assert "MEMORY.items = [str(x) for x in body" not in phone_link_source

        # Stop is scoped to the original request ID and can be registered
        # before the worker starts; no other chat task is affected.
        active_id = "pc-chat-cancel-active"
        active_event = threading.Event()
        with ap2_gui._DEVICE_CHAT_CANCEL_LOCK:
            ap2_gui._DEVICE_CHAT_ACTIVE[active_id] = active_event
        stopped, stop_msg = ap2_gui.cancel_device_chat(active_id)
        assert stopped and active_event.is_set(), stop_msg
        with ap2_gui._DEVICE_CHAT_CANCEL_LOCK:
            ap2_gui._DEVICE_CHAT_ACTIVE.pop(active_id, None)
        queued_id = "pc-chat-cancel-before-start"
        stopped, _ = ap2_gui.cancel_device_chat(queued_id)
        assert stopped
        finished_id = "pc-chat-already-finished"
        with ap2_gui._DEVICE_CHAT_CANCEL_LOCK:
            ap2_gui._DEVICE_CHAT_FINISHED[finished_id] = __import__("time").time()
        try:
            stopped, finished_msg = ap2_gui.cancel_device_chat(finished_id)
            assert stopped is False and "已经结束" in finished_msg, finished_msg
        finally:
            with ap2_gui._DEVICE_CHAT_CANCEL_LOCK:
                ap2_gui._DEVICE_CHAT_FINISHED.pop(finished_id, None)
        with mock.patch.object(ap2_gui, "load_cfg",
                               return_value={"api_key": "test"}):
            skipped = ap2_gui.execute_device_chat(
                "这条不应执行", request_id=queued_id)
        assert skipped[0] is False and "停止请求" in skipped[1], skipped

        # Streaming model requests close their response at the next chunk
        # boundary when the phone sends a stop signal.
        stream_event = threading.Event()
        class FakeStreamResponse:
            def __enter__(self): return self
            def __exit__(self, *args): return False
            def __iter__(self):
                yield b'data: {"choices":[{"delta":{"content":"first"}}]}\n'
                yield b'data: {"choices":[{"delta":{"content":"second"}}]}\n'
        with mock.patch.object(ap2_gui, "_chat_request", return_value=object()):
            with mock.patch.object(ap2_gui.urllib.request, "urlopen",
                                   return_value=FakeStreamResponse()):
                streamed = ap2_gui.chat_api_stream(
                    {}, [], lambda _text: stream_event.set(),
                    cancel_event=stream_event)
        assert streamed["content"] == "first", streamed

        # The actual phone-chat entry must turn a denied auto-approval
        # into a one-time phone prompt, not silently execute or permanently deny.
        flow_name = "__test_device_chat_confirmation_flow__"
        flow_called = []
        ap2_gui.DISPATCH[flow_name] = (
            lambda args: flow_called.append(dict(args)) or "手机确认后执行成功")
        flow_request_id = "pc-device-chat-confirm-flow"
        def fake_confirming_agent(_cfg, _history, **callbacks):
            assert callbacks["confirm_payment"]("测试高风险操作") is False
            callbacks["on_confirmation"]({
                "name": flow_name, "args": {"target": "exact-one"},
                "is_mcp": False, "description": "测试高风险操作",
            })
            return "AP2_CONFIRM_REQUIRED"
        try:
            with mock.patch.object(ap2_gui, "load_cfg",
                                   return_value={"api_key": "test"}):
                with mock.patch.object(ap2_gui, "run_agent",
                                       side_effect=fake_confirming_agent):
                    with mock.patch.object(ap2_gui, "load_json",
                                           return_value=[]):
                        with mock.patch.object(ap2_gui, "save_json"):
                            waiting = ap2_gui.execute_device_chat(
                                "执行测试高风险操作",
                                request_id=flow_request_id)
                            assert waiting[0] is True, waiting
                            assert waiting[1].startswith(
                                ap2_gui._DEVICE_CHAT_CONFIRM_PREFIX), waiting
                            payload = json.loads(waiting[1][
                                len(ap2_gui._DEVICE_CHAT_CONFIRM_PREFIX):])
                            assert payload.get("what") == "测试高风险操作"
                            assert flow_called == [], flow_called
                            approved = ap2_pc.execute(
                                "agent-chat-confirm", payload["id"], True)
                            replayed = ap2_pc.execute(
                                "agent-chat-confirm", payload["id"], True)
            assert approved[0] is True, approved
            assert replayed[0] is False, replayed
            assert flow_called == [{"target": "exact-one"}], flow_called
        finally:
            ap2_gui.DISPATCH.pop(flow_name, None)
            with ap2_gui._DEVICE_CHAT_CANCEL_LOCK:
                ap2_gui._DEVICE_CHAT_FINISHED.pop(flow_request_id, None)

        # Approval tokens are one-time and execute only their stored tool call.
        token = "pc-one-time-confirm-test"
        called = []
        ap2_gui.DISPATCH["__test_one_time_confirm__"] = (
            lambda args: called.append(dict(args)) or "已执行测试操作")
        ap2_gui._DEVICE_CHAT_PENDING[token] = {
            "name": "__test_one_time_confirm__", "args": {"target": "only-this"},
            "is_mcp": False, "expires_at": __import__("time").time() + 60,
        }
        try:
            with mock.patch.object(ap2_gui, "load_json", return_value=[]):
                with mock.patch.object(ap2_gui, "save_json"):
                    approved = ap2_gui.confirm_device_chat(token)
                    replayed = ap2_gui.confirm_device_chat(token)
            assert approved[0] is True, approved
            assert replayed[0] is False, replayed
            assert called == [{"target": "only-this"}], called
        finally:
            ap2_gui.DISPATCH.pop("__test_one_time_confirm__", None)
    ap2_pc.DATA_DIR = old_data_dir

    # Permission gate: allow_phone_control=False -> 403
    ap2_pc.CFG["allow_phone_control"] = False
    try:
        good_client.send_input({"type": "key", "key": "enter", "width": 100, "height": 100})
        raise AssertionError("allow_phone_control=False must reject /input")
    except urllib.error.HTTPError as e:
        assert e.code == 403, e.code

    # Permission gate: allow_screen_view=False -> 403 on /screen/meta
    ap2_pc.CFG["allow_screen_view"] = False
    try:
        good_client.get_meta()
        raise AssertionError("allow_screen_view=False must reject /screen/meta")
    except urllib.error.HTTPError as e:
        assert e.code == 403, e.code
finally:
    server.shutdown()
    server.server_close()
    if old_pair is None:
        ap2_pc.CFG.pop("pair_code", None)
    else:
        ap2_pc.CFG["pair_code"] = old_pair
    if old_view is None:
        ap2_pc.CFG.pop("allow_screen_view", None)
    else:
        ap2_pc.CFG["allow_screen_view"] = old_view
    if old_ctrl is None:
        ap2_pc.CFG.pop("allow_phone_control", None)
    else:
        ap2_pc.CFG["allow_phone_control"] = old_ctrl

print("test_remote_desktop ok")
