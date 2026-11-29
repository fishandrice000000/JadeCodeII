"""运行 Pi 的原生 RPC 会话，并复用 file_backup 的工作树与判分器。"""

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

import benchmark as bench
from benchmark_observation import local_environment, now_ms
from pi_model_broker import MODEL, OUTPUT, PROVIDER, TOKEN_FIELDS, WINDOW, model_broker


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
        shutil.copyfile(bench.EVAL / "images/pi-rpc.mjs", context / "pi-rpc.mjs")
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
    bench.write_json(agent / "models.json", {"providers": {PROVIDER: {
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
            for line in self.process.stdout:
                try:
                    record = json.loads(line)
                except ValueError:
                    record = {"type": "invalid_rpc_line", "line": line}
                self.log.write(json.dumps(record, ensure_ascii=False) + "\n")
                self.log.flush()
                # Partial deltas are archived but do not affect protocol boundaries.
                if record.get("type") != "message_update":
                    self.events.put(record)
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
            if record.get("type") == "invalid_rpc_line":
                raise RuntimeError("Pi emitted a malformed RPC line")
            if record.get("type") in {"auto_retry_start", "summarization_retry_scheduled"}:
                self.retries += 1
            return record
        raise RuntimeError("Pi RPC was cancelled or timed out")

    def send(self, kind, **fields):
        self.sequence += 1
        request = {"id": str(self.sequence), "type": kind, **fields}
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

    def prompt(self, message, receipt, persist):
        response_id = self.send("prompt", message=message)
        last_reply = None
        settled = None
        while settled is None or "acceptedAtMs" not in receipt:
            event = self.receive()
            if event.get("id") == response_id and event["type"] == "response":
                disposition = event.get("data", {}).get("disposition")
                if not event.get("success") or disposition != "started":
                    receipt.update(status="REJECTED", disposition=disposition)
                    raise RuntimeError("Pi did not start the submitted prompt")
                receipt.update(acceptedAtMs=now_ms(), status="RUNNING")
                persist()
            elif event["type"] == "message_end" and event.get("message", {}).get("role") == "assistant":
                last_reply = event["message"]
            elif event["type"] == "tool_execution_end" and not event.get("isError"):
                receipt.setdefault("firstSuccessfulTool", {key: event[key] for key in ("toolName", "toolCallId")})
            elif event["type"] == "agent_settled":
                settled = event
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


def verify_saved_prompt(session, archive, run):
    """Check the native session for an unconfirmed send without resubmitting it."""
    for path in (session / "state/sessions").rglob("*.jsonl"):
        with path.open(encoding="utf-8") as stream:
            for line in stream:
                try:
                    entry = json.loads(line)
                except ValueError:
                    continue
                message = entry.get("message", {})
                if message.get("role") != "user":
                    continue
                parts = message.get("content", [])
                content = parts if isinstance(parts, str) else "".join(
                    part.get("text", "") for part in parts if part.get("type") == "text")
                if bench.json_digest(content) == run["promptSha256"]:
                    return {"sessionFile": path.relative_to(archive).as_posix(), "messageId": entry.get("id")}
    return None


def run_trial(case, archive, image, upstream, cancel):
    archive.mkdir(mode=0o700)
    result = {"trialId": archive.name, "runs": [], "sessions": [], "patches": {}, "errors": [],
              "nativeRetries": 0}
    persist = lambda: bench.write_json(archive / "progress.json", result)
    with tempfile.TemporaryDirectory(prefix="jadecodeii-pi-") as directory:
        scratch = Path(directory)
        workspace = scratch / "workspace"
        baseline = bench.start_workspace(case["repository"], case["baseCommit"], workspace)
        bench.write_json(archive / "manifest.json", {"piVersion": VERSION, "piImage": image, "case": case,
                         "starterTree": bench.git(workspace, "rev-parse", "HEAD^{tree}").decode().strip()})
        checkpoints = {*case["gradeAfterRuns"], sum(map(len, case["sessions"]))}
        try:
            socket_dir = scratch / "broker"
            socket_dir.mkdir()
            with model_broker(socket_dir, archive / "model", upstream) as broker:
                for index, prompts in enumerate(case["sessions"], 1):
                    session = archive / f"session-{index}"
                    session.mkdir()
                    # Docker receives only the current Session state directory.
                    state_dir = session / "state"
                    state_dir.mkdir()
                    with pi_session(image, workspace, state_dir, socket_dir, session, cancel) as rpc:
                        try:
                            state = rpc.state()
                            bench.write_json(session / "initial-state.json", state)
                            result["sessions"].append({"number": index, "sessionId": state["sessionId"]})
                            for prompt in prompts:
                                run = {"number": len(result["runs"]) + 1, "sessionNumber": index,
                                       "sessionId": state["sessionId"], "status": "UNCONFIRMED",
                                       "promptSha256": bench.json_digest(prompt), "sentAtMs": now_ms()}
                                result["runs"].append(run)
                                persist()
                                with broker.guard:
                                    broker.current = {"runNumber": run["number"], "sessionNumber": index,
                                                      "sessionId": state["sessionId"]}
                                try:
                                    rpc.prompt(prompt, run, persist)
                                except Exception:
                                    result["executionEndedAtMs"] = now_ms()
                                    raise
                                finally:
                                    with broker.guard:
                                        broker.current = None
                                    persist()
                                if run["status"] != "COMPLETED":
                                    break
                        finally:
                            result["nativeRetries"] += rpc.retries
                    if run["status"] != "COMPLETED":
                        break
                    if run["number"] in checkpoints:
                        stage = "final" if index == len(case["sessions"]) else str(run["number"])
                        patch = archive / ("patch.diff" if stage == "final" else f"checkpoints/{stage}.diff")
                        patch.parent.mkdir(exist_ok=True)
                        bench.save_patch(workspace, baseline, scratch / "patch.index", patch)
                        result["patches"][stage] = {"path": patch.relative_to(archive).as_posix(),
                                                    "runNumber": run["number"], "complete": True,
                                                    "sha256": bench.file_digest(patch), "capturedAtMs": now_ms()}
                        persist()
        except (OSError, ValueError, KeyError, RuntimeError, subprocess.SubprocessError) as error:
            result.setdefault("executionEndedAtMs", now_ms())
            bench.record_error(result, "run", error)
            if result["runs"] and result["runs"][-1]["status"] in {"RUNNING", "UNCONFIRMED"}:
                last = result["runs"][-1]
                last["savedPrompt"] = verify_saved_prompt(session, archive, last)
                if last["status"] == "RUNNING" or last["savedPrompt"]:
                    last["status"] = "INTERRUPTED"
        if result["runs"]:
            result.setdefault("executionEndedAtMs", result["runs"][-1].get("finishedAtMs", now_ms()))
        for stage, patch in result["patches"].items():
            try:
                patch["status"] = bench.grade(case, archive, scratch, 1800, None if stage == "final" else int(stage))
            except (OSError, ValueError, subprocess.SubprocessError) as error:
                patch["status"] = "ERROR"
                bench.record_error(result, f"grader-{stage}", error)
        if result["errors"] or any(patch["status"] == "ERROR" for patch in result["patches"].values()):
            result["status"] = "INCOMPLETE"
        elif "final" not in result["patches"]:
            result["status"] = "RUN_ABORTED"
        else:
            result["status"] = "PASSED" if all(p["status"] == "PASSED" for p in result["patches"].values()) else "TEST_FAILED"
        bench.write_json(archive / "result.json", result)
    return result


def usage(archive):
    attempts = [bench.read_json(path) for path in sorted((archive / "model").glob("*/attempt.json"))]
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


def session_boundaries(archive, result):
    boundaries = []
    attempts = {}
    for path in sorted((archive / "model").glob("*/attempt.json")):
        attempts.setdefault(bench.read_json(path)["runNumber"], path)
    for session in result["sessions"]:
        index = session["number"]
        run = next((r for r in result["runs"] if r["sessionNumber"] == index), None)
        if run is None:
            continue
        first = attempts.get(run["number"])
        boundaries.append({**session, "firstRun": run["number"], "firstSuccessfulTool": run.get("firstSuccessfulTool"),
                           "firstModelRequest": str(first.with_name("request.json")) if first else None,
                           "events": str(archive / f"session-{index}/events.jsonl")})
    return boundaries
