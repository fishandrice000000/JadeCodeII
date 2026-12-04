"""Deterministic replies for both native protocols, without a model provider."""
import io
import json
from email.message import Message

from eval.agents.pi.broker import MODEL

def reply(*content):
    return [{"reply": {"content": content, "inputTokens": 12, "cacheReadTokens": 8, "cacheWriteTokens": 0,
                       "outputTokens": 4, "stopReason": "end_turn"}}]


def tool(name, **arguments):
    return reply({"type": "toolCall", "providerCallId": f"call-{name}", "name": name, "arguments": arguments})


def verify(passed):
    return tool("submit_verification_report", passed=passed, summary="固定验收", evidence=["固定证据"])


def fixture_reply(content, *, tool=False):
    usage = {"input_tokens": 10, "cache_read_input_tokens": 5, "cache_creation_input_tokens": 2, "output_tokens": 0}
    message = {"id": "msg_bench", "type": "message", "role": "assistant", "content": [],
               "model": MODEL, "stop_reason": None, "stop_sequence": None, "usage": usage}
    block = {"type": "text", "text": ""}
    delta = {"type": "text_delta", "text": content}
    if tool:
        block = {"type": "tool_use", "id": "toolu_bench", "name": "bash", "input": {}}
        delta = {"type": "input_json_delta", "partial_json": json.dumps({"command": content})}
    events = [
        ("message_start", {"message": message}),
        ("content_block_start", {"index": 0, "content_block": block}),
        ("content_block_delta", {"index": 0, "delta": delta}),
        ("content_block_stop", {"index": 0}),
        ("message_delta", {"delta": {"stop_reason": "tool_use" if tool else "end_turn", "stop_sequence": None},
                           "usage": {"output_tokens": 3}}),
        ("message_stop", {}),
    ]
    body = "".join(f"event: {name}\ndata: {json.dumps(dict(data, type=name))}\n\n" for name, data in events)
    return response(200, body.encode(), "text/event-stream")


def response(status, body, content_type="application/json"):
    headers = Message()
    headers["Content-Type"] = content_type
    return status, headers, io.BytesIO(body), None
