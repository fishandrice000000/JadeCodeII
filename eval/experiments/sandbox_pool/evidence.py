"""Validate tool receipts against the workload, SQLite and Docker lifecycle events."""
import json
import re
import subprocess
import time
from contextlib import closing, contextmanager

from eval.agents.jade import metrics, service
from eval.engine.files import EVAL
from .workload import expected_output, fixture_content


def require(condition, detail):
    if not condition:
        raise ValueError(detail)


@contextmanager
def docker_events(path):
    since = time.time_ns()
    args = ["docker", "events", "--since", f"{since // 10**9}.{since % 10**9:09}", "--format", "{{json .}}",
            "--filter", "type=container", "--filter", "label=jadecodeii.sandbox.id"]
    for action in ("create", "start", "die", "destroy"):
        args.extend(("--filter", "event=" + action))
    with path.open("wb") as stream, subprocess.Popen(args, stdout=stream) as process:
        try:
            yield
        finally:
            process.terminate()
            process.wait(timeout=10)
            if process.returncode not in (0, -15, 143):
                raise RuntimeError(f"Docker event stream exited {process.returncode}")


def receipts(database, runs, accepted, roots, strategy):
    sql = """
        SELECT u.docker_id AS dockerId,u.generation,u.session_id AS session,s.executor_run_id AS run,
               c.requested,c.grant_id AS grantId,g.root AS grantedRoot,g.task_wide,g.revoked_at,
               t.id AS call,t.tool_name AS tool,r.output,r.source,r.status,r.exit_code,
               s.registered_at AS registeredMs,r.committed_at AS resultMs,u.parked_at AS parkedMs,
               (SELECT count(*) FROM agent_tool_attempts a WHERE a.tool_call_id=t.id) AS attempts
        FROM executor_environment_uses u JOIN sandbox_registrations s ON s.id=u.registration_id
        JOIN external_workspace_calls c ON c.call_id=s.external_tool_call_id
        JOIN directory_grants g ON g.id=c.grant_id AND g.task_id=c.task_id
        JOIN agent_tool_calls t ON t.id=c.call_id JOIN agent_tool_results r ON r.tool_call_id=t.id
        ORDER BY s.rowid
    """
    with closing(metrics.open_trace(database)) as db:
        rows = metrics.rows(db, sql)
    calls = [(run, message, call) for run, message in zip(runs, accepted, strict=True) for call in run.calls]
    require(len(calls) == len(rows), "External tool receipt count differs from workload")
    seen = {}
    new_ids = set()
    grants = {}
    for row, (run, message, call) in zip(rows, calls, strict=True):
        require(row["run"] == message["runId"] and row["session"] == message["sessionId"], row)
        require(row["tool"] == call.tool and row["requested"] == row["grantedRoot"] == str(roots[call.root]), row)
        require(grants.setdefault(call.root, row["grantId"]) == row["grantId"], row)
        require(row["task_wide"] and row["revoked_at"] is None and row["attempts"] == 1, row)
        require(row["status"] == "SUCCESS" and row["source"] == "WORKER" and row["exit_code"] in (0, None), row)
        header, _, output = row.pop("output").partition("\n")
        stamp = re.fullmatch(r"POOL_WORKER (\S+) (\d+) (\d+) true", header)
        require(stamp and stamp[1] == row["call"], (row, header))
        if call.tool == "read_file":
            require(output.partition("\n")[2] == fixture_content(call.root), (row, output))
        elif call.tool == "grep":
            require(output.splitlines() == [expected_output(call)], (row, output))
        else:
            require(row["exit_code"] == 0 and output.splitlines() == [
                "--- stdout ---", expected_output(call) + "  -"], (row, output))
        row.update(workerStartMs=int(stamp[2]), workerFinishMs=int(stamp[3]), warmup=run.warmup,
                   hostSubmitMs=message["hostSubmitMs"], expected=expected_output(call))
        require(row["hostSubmitMs"] <= row["registeredMs"] <= row["workerStartMs"] <= row["workerFinishMs"]
                <= row["resultMs"] <= row["parkedMs"], row)
        key = (call.root, row["session"] if strategy == "session" else None)
        previous = seen.get(key)
        if previous and strategy != "per-call":
            require(row["dockerId"] == previous["dockerId"] and row["generation"] == previous["generation"] + 1, row)
        else:
            require(row["generation"] == 1 and row["dockerId"] not in new_ids, row)
            new_ids.add(row["dockerId"])
        seen[key] = row
    for root, path in roots.items():
        require((path / "contract.txt").read_text() == fixture_content(root), path)
    return rows


def retained(rows, strategy):
    ids = {r["dockerId"] for r in rows}
    present = set(subprocess.check_output(["docker", "ps", "-aq", "--no-trunc"], text=True).split()) & ids
    require(present == (set() if strategy == "per-call" else ids), "Unexpected remaining external containers")
    sizes = {}
    if present:
        info = json.loads(subprocess.check_output(["docker", "inspect", "--size", *sorted(present)]))
        expected = {r["dockerId"]: r["grantedRoot"] for r in rows}
        for item in info:
            mounts = [m for m in item["Mounts"] if m["Destination"] == "/workspace"]
            require(not item["State"]["Running"] and len(mounts) == 1 and not mounts[0]["RW"]
                    and mounts[0]["Source"] == expected[item["Id"]] and item["SizeRw"] >= 0, item["Id"])
            sizes[item["Id"]] = item["SizeRw"]
    return sizes


def collect(database):
    output = subprocess.check_output(service.java(EVAL / "java/SandboxPoolGc.java", database), text=True, timeout=120)
    return float(output.strip())


def lifecycle(path, rows):
    ids = {r["dockerId"] for r in rows}
    deadline = time.monotonic() + 8
    while True:
        events = []
        for line in path.read_bytes().splitlines(keepends=True):
            if not line.endswith(b"\n"):
                continue
            event = json.loads(line)
            if event["Actor"]["ID"] in ids:
                events.append({"id": event["Actor"]["ID"], "action": event["Action"], "ns": event["timeNano"]})
        if {e["id"] for e in events if e["action"] == "destroy"} == ids:
            break
        if time.monotonic() >= deadline:
            raise ValueError("Missing Docker destroy events for this trial")
        time.sleep(.05)
    parked = set()
    peak = 0
    for e in events:
        if e["action"] == "die":
            parked.add(e["id"])
        else:
            parked.discard(e["id"])
        peak = max(peak, len(parked))
    for container in ids:
        actions = [e["action"] for e in events if e["id"] == container]
        uses = sum(r["dockerId"] == container for r in rows)
        require(actions == ["create", *(["start", "die"] * uses), "destroy"], (container, actions))
    return events, peak
