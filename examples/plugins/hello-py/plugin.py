#!/usr/bin/env python3
"""Pilot 跨进程 Python 示例插件（P6）：通过 stdio JSON-RPC 2.0 暴露只读统计工具。"""
import json
import sys

TOOLS = [
    {
        "name": "py_stats",
        "description": "计算数字列表的个数与总和",
        "readOnly": True,
        "parameters": {
            "type": "object",
            "properties": {"numbers": {"type": "array", "items": {"type": "number"}}},
            "required": ["numbers"],
            "additionalProperties": False,
        },
    }
]


def send(obj):
    sys.stdout.write(json.dumps(obj, ensure_ascii=False) + "\n")
    sys.stdout.flush()


for raw in sys.stdin:
    line = raw.strip()
    if not line:
        continue
    try:
        req = json.loads(line)
    except Exception:
        continue
    method = req.get("method")
    req_id = req.get("id")
    if method == "plugin.shutdown":
        break
    if method == "plugin.describe":
        send({"jsonrpc": "2.0", "id": req_id, "result": {"id": "hello-py", "version": "1.0.0", "tools": TOOLS}})
    elif method == "tool.call":
        params = req.get("params") or {}
        if params.get("name") == "py_stats":
            nums = (params.get("arguments") or {}).get("numbers") or []
            total = sum(float(x) for x in nums)
            send({"jsonrpc": "2.0", "id": req_id, "result": {"text": f"count={len(nums)} sum={total:g}"}})
        else:
            send({"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": "未知工具"}})
    elif req_id is not None:
        send({"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": f"未知方法：{method}"}})
