"""Run one fresh scripted service and archive independently checked pool observations."""
import shutil
import time
import uuid
from contextlib import ExitStack, closing
from tempfile import TemporaryDirectory
from pathlib import Path

from eval.agents.jade import metrics, service
from eval.engine.files import file_digest, now_ms, write_json
from . import evidence, workload
from .build import PoolAgent


def complete(session, n, allowed, output):
    trial = session.trial
    receipt = {"native": {}, "number": n, "requestId": uuid.uuid4().hex, "status": "UNCONFIRMED"}
    path = output / f"message-{n}.json"

    def persist():
        write_json(path, receipt)

    start = now_ms()
    accepted = session.accept("按契约更新适配器并核对接口", receipt, persist)
    run = accepted["runId"]
    with closing(metrics.open_trace(trial.db)) as db:
        deadline = time.monotonic() + 150
        while time.monotonic() < deadline:
            if trial.process.poll() is not None:
                raise RuntimeError("Service exited before Run completion")
            pending = db.execute("""
                SELECT a.tool_call_id,x.requested,a.network_targets FROM agent_tool_approvals a
                JOIN external_workspace_calls x ON x.call_id=a.tool_call_id
                WHERE x.run_id=? AND a.decision IS NULL
            """, (run,)).fetchone()
            if pending:
                evidence.require(pending["requested"] in allowed and pending["network_targets"] == "[]", dict(pending))
                service.request(trial.address, "POST", "/tool-calls/" + pending["tool_call_id"] + "/decision",
                                {"decision": "APPROVED", "directoryChoice": "DIRECTORY_TASK"})
            status = db.execute("SELECT status FROM executor_runs WHERE id=?", (run,)).fetchone()[0]
            if status in service.TERMINAL:
                receipt["status"] = status
                persist()
                evidence.require(status == "COMPLETED", (run, status))
                return {**accepted, "hostSubmitMs": start}
            time.sleep(.01)
    raise TimeoutError(f"{run} exceeded benchmark time limit")


def run_arm(scenario, strategy, pair, smoke, classes, probe_image, image, output):
    output.mkdir(parents=True)
    result = {"scenario": scenario, "strategy": strategy, "pair": pair, "smoke": smoke, "status": "INCOMPLETE"}
    write_json(output / "result.json", result)
    try:
        with TemporaryDirectory(prefix="jade-pool-trial-") as temp:
            scratch = Path(temp)
            runs = workload.workload(scenario, smoke)
            workspace, roots, template = workload.prepare(scratch, runs, scenario == "sdk")
            shutil.copyfile(template.parent / "model.json", output / "model.json")
            write_json(output / "workload.json", [
                {"session": run.session + 1, "warmup": run.warmup,
                 "calls": [{"root": c.root, "tool": c.tool, "expected": workload.expected_output(c)}
                           for c in run.calls]} for run in runs])
            agent = PoolAgent(template, classes=classes, probe_image=probe_image)
            case = {"repository": workspace, "goal": "核对 SDK 契约", "image": image}
            events_path = scratch / "events.jsonl"
            with evidence.docker_events(events_path), agent.start(case, output, scratch, workspace) as trial:
                with ExitStack() as stack:
                    sessions = [stack.enter_context(trial.session(i + 1)) for i in range(1 + max(r.session for r in runs))]
                    allowed = {str(root) for root in roots.values()}
                    accepted = []
                    for n, run in enumerate(runs, 1):
                        if n == 1 or (not run.warmup and runs[n - 2].warmup):
                            start = time.monotonic_ns()
                        accepted.append(complete(sessions[run.session], n, allowed, output))
                    if scenario == "sdk":
                        workload.check_contract(workspace, output / "grader.log")
                    elapsed = (time.monotonic_ns() - start) / 1_000_000
                if scenario == "sdk":
                    shutil.copyfile(workspace / "adapter.py", output / "adapter.py")
                rows = evidence.receipts(trial.db, runs, accepted, roots, strategy)
                write_json(output / "calls.json", rows)
                sizes = evidence.retained(rows, strategy)
                gc_ms = evidence.collect(trial.db)
                events, peak = evidence.lifecycle(events_path, rows)
                write_json(output / "events.json", events)
                measured = [r for r in rows if not r["warmup"]]
                hits = sum(r["generation"] > 1 for r in measured)
                result.update(elapsedMs=elapsed, calls=len(measured), hits=hits, creates=len(measured) - hits,
                              hitRate=hits / len(measured), stoppedPeak=peak, retainedBytes=sum(sizes.values()),
                              stoppedAtFinish=len(sizes), gcMs=gc_ms)
                if scenario in workload.TOOLS:
                    row, = measured
                    result.update(dispatchMs=row["workerStartMs"] - row["registeredMs"],
                                  workerToReceiptMs=row["resultMs"] - row["workerStartMs"],
                                  workerExecutionMs=row["workerFinishMs"] - row["workerStartMs"],
                                  submitToParkMs=row["parkedMs"] - row["hostSubmitMs"])
        result["evidenceSha256"] = {name: file_digest(output / name) for name in
                                    ("trace.sqlite", "calls.json", "events.json", "workload.json", "model.json")}
        result["status"] = "PASSED"
    except Exception as error:
        result["error"] = repr(error)
        raise
    finally:
        write_json(output / "result.json", result)
    return result
