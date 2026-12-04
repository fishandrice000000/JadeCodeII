"""Prepare Pi images, drive native RPC and record session events."""

import json
import os
import queue
import shutil
import subprocess
import tempfile
import threading
import time
import uuid
from contextlib import contextmanager
from pathlib import Path

from eval.engine.files import EVAL, read_json, write_json, local_environment, now_ms
from .broker import MODEL, OUTPUT, PROVIDER, TOKEN_FIELDS, WINDOW


VERSION = "1.6.1"
CLI = "/opt/pi/node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli.js"
PI_ENV = {"HOME": "/state", "PI_CODING_AGENT_DIR": "/state/agent", "XDG_CONFIG_HOME": "/state",
          "NO_UPDATE_NOTIFIER": "1"}


def docker(*args, env=None, **options):
    return subprocess.run(["docker", *map(str, args)], check=True,
                          env=local_environment() if env is None else env, **options)


def prepare_image(base, output, pi_release, node):
    """Build from the evaluated Worker plus the installed Pi package and Node."""
    with tempfile.TemporaryDirectory(prefix="jadecodeii-pi-build-") as directory:
        context = Path(directory)
        shutil.copytree(pi_release / "node_modules", context / "node_modules", symlinks=True)
        shutil.copy2(node, context / "node")
        shutil.copyfile(EVAL / "images/pi-rpc.mjs", context / "pi-rpc.mjs")
        (context / "Dockerfile").write_text(
            f"FROM {base}\n"
            "COPY node /usr/local/bin/node\n"
            "COPY node_modules /opt/pi/node_modules\n"
            "COPY pi-rpc.mjs /opt/pi/relay.mjs\n", encoding="utf-8")
        iid = output / "pi-image.id"
        # The local Worker is untagged. The legacy builder resolves its image ID locally.
        docker("build", "--network", "none", "--iidfile", iid, context,
               env={**local_environment(), "DOCKER_BUILDKIT": "0"})
    image = iid.read_text(encoding="utf-8").strip()
    version = docker("run", "--rm", "--network", "none", "--entrypoint", "node", image, CLI, "--version",
                     capture_output=True, text=True).stdout.strip()
    if version != VERSION:
        raise ValueError(f"Pi version mismatch: expected {VERSION}, got {version}")
    return image


def write_config(state):
    agent = state / "agent"
    agent.mkdir()
    write_json(agent / "models.json", {"providers": {PROVIDER: {
        "baseUrl": "http://127.0.0.1:8123", "api": "anthropic-messages", "apiKey": "benchmark-loopback",
        "models": [{"id": MODEL, "name": MODEL, "reasoning": True, "input": ["text"],
                    "contextWindow": WINDOW, "maxTokens": OUTPUT, "compat": {"forceAdaptiveThinking": True}}],
    }}})


class Rpc:
    def __init__(self, process, log, cancel):
        self.process = process
        self.log = log
        self.cancel = cancel
        self.events = queue.Queue()
        self.sequence = 0
        self.retries = 0
        self.reader = threading.Thread(target=self.read, daemon=True)
        self.reader.start()

    def read(self):
        try:
            for number, line in enumerate(self.process.stdout, 1):
                try:
                    record = json.loads(line)
                except ValueError:
                    record = {"type": "invalid_rpc_line", "line": line}
                self.log.write(json.dumps(record, ensure_ascii=False) + "\n")
                self.log.flush()
                # Partial deltas are archived but do not affect protocol boundaries.
                if record.get("type") != "message_update":
                    self.events.put((number, record))
        finally:
            self.events.put(None)

    def receive(self, deadline=None):
        while not self.cancel.is_set() and (deadline is None or time.monotonic() < deadline):
            try:
                record = self.events.get(timeout=0.25)
            except queue.Empty:
                continue
            if record is None:
                raise RuntimeError("Pi exited before confirming the current RPC operation")
            self.event_line, record = record
            if record.get("type") == "invalid_rpc_line":
                raise RuntimeError("Pi emitted a malformed RPC line")
            if record.get("type") in {"auto_retry_start", "summarization_retry_scheduled"}:
                self.retries += 1
            return record
        raise RuntimeError("Pi RPC was cancelled or timed out")

    def send(self, kind, *, request_id=None, **fields):
        self.sequence += 1
        request = {"id": request_id or str(self.sequence), "type": kind, **fields}
        self.process.stdin.write(json.dumps(request, ensure_ascii=False) + "\n")
        self.process.stdin.flush()
        return request["id"]

    def state(self):
        response_id = self.send("get_state")
        deadline = time.monotonic() + 45
        while (response := self.receive(deadline)).get("id") != response_id or response["type"] != "response":
            continue
        if not response.get("success"):
            raise RuntimeError("Pi rejected get_state")
        state = response["data"]
        model = state.get("model", {})
        if ((model.get("provider"), model.get("id"), state.get("thinkingLevel"),
             model.get("contextWindow"), model.get("maxTokens")) != (PROVIDER, MODEL, "high", WINDOW, OUTPUT)
                or state.get("messageCount") != 0 or not state.get("autoCompactionEnabled")):
            raise RuntimeError("Pi did not start with the pinned model, empty history and auto-compaction")
        return state

    def prompt(self, message, receipt, persist, timeout):
        deadline = None if timeout is None else time.monotonic() + timeout
        response_id = self.send("prompt", request_id=receipt["requestId"], message=message)
        last_reply = None
        settled = None
        while settled is None or "acceptedAtMs" not in receipt:
            event = self.receive(deadline)
            if event.get("id") == response_id and event["type"] == "response":
                disposition = event.get("data", {}).get("disposition")
                if not event.get("success") or disposition != "started":
                    receipt.update(status="REJECTED", disposition=disposition)
                    raise RuntimeError("Pi did not start the submitted prompt")
                receipt["native"].update(requestId=response_id, acceptedLine=self.event_line)
                receipt.update(acceptedAtMs=now_ms(), status="RUNNING")
                persist()
            elif event["type"] == "message_end" and event.get("message", {}).get("role") == "assistant":
                last_reply = event["message"]
            elif event["type"] == "tool_execution_end" and not event.get("isError"):
                receipt.setdefault("firstSuccessfulTool", {key: event[key] for key in ("toolName", "toolCallId")})
            elif event["type"] == "agent_settled":
                settled = event
                receipt["native"]["settledLine"] = self.event_line
        reason = (last_reply or {}).get("stopReason")
        status = "COMPLETED" if not settled.get("aborted") and reason == "stop" else "ABORTED"
        receipt.update(status=status, finishedAtMs=now_ms(), stopReason=reason)
        if status == "ABORTED":
            receipt["error"] = (last_reply or {}).get("errorMessage") or "Pi did not settle with a complete reply"


@contextmanager
def pi_session(image, workspace, state_dir, socket_dir, archive, cancel):
    write_config(state_dir)
    name = "jadecodeii-eval-pi-" + uuid.uuid4().hex
    uid, gid = os.getuid(), os.getgid()
    args = ["run", "--rm", "-i", "--name", name, "--network", "none", "--read-only",
            "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--user", f"{uid}:{gid}",
            "--tmpfs", "/tmp:rw,mode=1777", "--workdir", "/workspace", "--entrypoint", "node"]
    for key, value in PI_ENV.items():
        args.extend(("--env", f"{key}={value}"))
    for source, target, readonly in [(workspace, "/workspace", False), (state_dir, "/state", False),
                                     (socket_dir, "/broker", True)]:
        args.extend(("--mount", f"type=bind,src={source},dst={target}" + (",readonly" if readonly else "")))
    args.extend((image, "/opt/pi/relay.mjs", "--mode", "rpc", "--model", f"{PROVIDER}/{MODEL}",
                 "--thinking", "high", "--session-dir", "/state/sessions", "--no-mcp", "--no-extensions",
                 "--no-skills", "--no-prompt-templates", "--no-approve", "--no-context-files"))
    with ((archive / "stderr.log").open("w", encoding="utf-8") as stderr,
          (archive / "events.jsonl").open("w", encoding="utf-8") as events):
        process = subprocess.Popen(["docker", *args], env=local_environment(), stdin=subprocess.PIPE,
                                   stdout=subprocess.PIPE, stderr=stderr, text=True, encoding="utf-8",
                                   start_new_session=True)
        rpc = Rpc(process, events, cancel)
        try:
            yield rpc
        finally:
            try:
                process.stdin.close()
                process.wait(timeout=10)
            except (BrokenPipeError, subprocess.TimeoutExpired):
                pass
            subprocess.run(["docker", "rm", "-f", name], env=local_environment(), timeout=20,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            if process.poll() is None:
                process.wait(timeout=10)
            rpc.reader.join(timeout=5)
            process.stdout.close()


def usage(archive):
    attempts = [read_json(path) for path in sorted((archive / "model").glob("*/attempt.json"))]
    counts = {}
    for field in TOKEN_FIELDS.values():
        values = [entry["usage"][field] for entry in attempts if field in entry.get("usage", {})]
        counts[field] = sum(values) if values else None
    eligible = [a["usage"] for a in attempts if a.get("completed")
                and all(f in a.get("usage", {}) for f in ("input_tokens", "cache_read_tokens", "cache_write_tokens"))]
    reads = sum(entry["cache_read_tokens"] for entry in eligible)
    inputs = sum(entry["input_tokens"] + entry["cache_write_tokens"] for entry in eligible) + reads
    return {"attempts": len(attempts), **counts,
            "missingEndRecords": sum(a.get("finishedAtMs") is None for a in attempts),
            "missingFinalUsage": sum(not a.get("finalUsage") for a in attempts),
            "cache_hit_rate": reads / inputs if inputs else None}
