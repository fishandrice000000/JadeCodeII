"""Check the normalized message receipt against the native agent recording."""
import hashlib
import json
from contextlib import closing

from .jade.metrics import open_trace


def verify(archive, agent, receipt):
    native = receipt["native"]
    source = (archive / native["evidence"]).resolve(strict=True)
    if not source.is_file() or not source.is_relative_to(archive.resolve()):
        raise ValueError("Execution evidence is outside the trial")
    if agent == "jade":
        with closing(open_trace(source)) as db:
            row = db.execute("""
                SELECT m.id, m.original_executor_run_id, m.body, r.status FROM session_input_messages m
                JOIN executor_runs r ON r.id=m.original_executor_run_id AND r.session_id=m.session_id
                WHERE m.session_id=? AND m.client_request_id=?
            """, (native["sessionId"], receipt["requestId"])).fetchone()
        valid = (row and row[0] == native["messageId"] and row[1] == native["runId"]
                 and hashlib.sha256(row[2].encode()).hexdigest() == native["bodySha256"]
                 and row[3] == receipt["status"])
    elif agent == "pi":
        ack, settled, user_digest = {}, {}, None
        with source.open() as stream:
            for n, line in enumerate(stream, 1):
                if n < native["acceptedLine"]:
                    continue
                event = json.loads(line)
                if n == native["acceptedLine"]:
                    ack = event
                elif event.get("type") == "message_end" and event.get("message", {}).get("role") == "user":
                    content = event["message"]["content"]
                    text = content if isinstance(content, str) else "".join(
                        part["text"] for part in content if part.get("type") == "text")
                    user_digest = hashlib.sha256(text.encode()).hexdigest()
                elif event.get("type") == "agent_settled":
                    if n == native["settledLine"]:
                        settled = event
                    break
                elif event.get("type") == "response" and event.get("command") == "prompt":
                    break
        state = json.loads((source.parent / "initial-state.json").read_text())
        valid = (state["sessionId"] == native["sessionId"] and ack.get("id") == receipt["requestId"]
                 and ack.get("type") == "response" and ack.get("success")
                 and ack.get("data", {}).get("disposition") == "started"
                 and user_digest == receipt["bodySha256"] and settled.get("type") == "agent_settled" and not settled.get("aborted"))
    else:
        return
    if not valid:
        raise ValueError(f"Native execution evidence conflicts with message {receipt['number']}")
