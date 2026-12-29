"""Regression test: cloud queue uploads survive concurrent Contents API writes."""
import base64
import json

import ap2_pc as pc

old_cfg = pc.CFG
old_queue_file = pc.QUEUE_FILE
old_encrypt = pc.encrypt
old_http = pc.http
old_fetch = pc.fetch_queue
old_cache = dict(pc._queue_cache)
try:
    pc.CFG = {"repo": "owner/repo", "token": "test-token"}
    pc.QUEUE_FILE = "queue.json"
    pc.encrypt = lambda value: value
    pc._queue_cache.update(etag='"stale"', queue=[{"id": "stale"}],
                           sha="old-sha")

    calls = []
    def fake_http(method, url, data=None, headers=None, **kwargs):
        assert method == "PUT"
        payload = json.loads(data.decode("utf-8"))
        decoded = base64.b64decode(payload["content"]).decode("utf-8")
        calls.append((payload, json.loads(decoded)))
        return (409, "sha conflict") if len(calls) == 1 else (200, "ok")

    def fake_fetch():
        assert pc._queue_cache["etag"] is None
        assert pc._queue_cache["queue"] is None
        return ([{"id": "phone-update", "type": "pc",
                  "status": "待电脑处理", "at": 20}], "fresh-sha")

    pc.http = fake_http
    pc.fetch_queue = fake_fetch
    pc.push_queue([{"id": "pc-result", "type": "pc",
                    "status": "已执行", "result": "done", "at": 10}],
                  "old-sha")

    assert len(calls) == 2, len(calls)
    assert calls[0][0]["sha"] == "old-sha"
    assert calls[1][0]["sha"] == "fresh-sha"
    merged_ids = {item["id"] for item in calls[1][1]}
    assert merged_ids == {"pc-result", "phone-update"}, merged_ids
    assert pc._queue_cache == {"etag": None, "queue": None, "sha": None}
finally:
    pc.CFG = old_cfg
    pc.QUEUE_FILE = old_queue_file
    pc.encrypt = old_encrypt
    pc.http = old_http
    pc.fetch_queue = old_fetch
    pc._queue_cache.update(old_cache)

print("test_queue_push ok")
