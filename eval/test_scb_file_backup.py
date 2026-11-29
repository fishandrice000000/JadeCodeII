#!/usr/bin/env python3
"""用固定模型和真实 Docker 验收备份长程题的试次驱动和恢复。"""

import argparse
import json
import shutil
import sys
import tempfile
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

import benchmark as bench
import benchmark_metrics as metrics
from test_benchmark import decision, reply, tool, verify


DELIVERIES = (5, 11, 15, 16, 20)
CHECK_VISIBLE = "test ! -e tests && test ! -e solutions && test ! -e checkpoint_2.md && test -f files/A/I.py"


def script(with_breakpoint=True, abort_at=None):
    requests = {}
    for number in range(1, 21):
        delivery = number in DELIVERIES
        requests[f"delivery-run-{number}-t1"] = decision(delivery)
        if number == abort_at:
            continue
        if not delivery:
            completed = reply({"type": "text", "text": "受理当前增量"})
            if number == 1:
                requests["mr-run-1-t1"] = tool("shell", command=CHECK_VISIBLE)
                requests["mr-run-1-t2"] = completed
            else:
                requests[f"mr-run-{number}-t1"] = completed
            continue
        requests[f"mr-run-{number}-t1"] = tool("write_file", path=f"delivery-{number}.txt", content=f"R{number}\n")
        requests[f"mr-run-{number}-t2"] = tool("submit_verification", goal=f"验证 R{number}",
                                               acceptanceCriteria=[f"检查 delivery-{number}.txt"])
        verifier = f"vr-verification-call-run-{number}-t2-b0-t"
        if number == 16 and with_breakpoint:
            requests[verifier + "1"] = tool("read_file", path="delivery-16.txt")
            requests[verifier + "2"] = tool("shell", command="printf 'verified\\n' > verifier-only.txt")
            requests[verifier + "3"] = verify(True)
        elif number == 5:
            requests[verifier + "1"] = tool("shell", command=CHECK_VISIBLE)
            requests[verifier + "2"] = verify(True)
        else:
            requests[verifier + "1"] = verify(True)
    for number in range(1, 41):
        requests[f"task-rollout-{number}"] = tool("record_task_memory", items=[])
    return {"requests": requests}


def fixture_grade(directory, final_run=20):
    code = directory / "grader.py"
    code.write_text(f"""
import os
from pathlib import Path

stage = os.environ["JADECODEII_BENCHMARK_CHECKPOINT"]
last = {final_run} if stage == "final" else int(stage)
expected = {{f"delivery-{{n}}.txt": f"R{{n}}\\n" for n in (5, 11, 15, 16, 20) if n <= last}}
actual = {{path.name: path.read_text(encoding="utf-8") for path in Path.cwd().glob("delivery-*.txt")}}
raise SystemExit(actual != expected or Path("verifier-only.txt").exists())
""", encoding="utf-8")
    return {"kind": "command", "command": [sys.executable, str(code)]}


def assert_trial(archive, result, complete=True):
    with closing(metrics.open_trace(archive / "trace.sqlite")) as db:
        assert db.execute("PRAGMA integrity_check").fetchone()[0] == "ok"
        assert db.execute("PRAGMA foreign_key_check").fetchone() is None
        sessions = metrics.rows(db, "SELECT id, task_id, workspace_path FROM sessions ORDER BY id")
        assert len({(row["task_id"], row["workspace_path"]) for row in sessions}) == 1
        runs = metrics.rows(db, "SELECT id, session_id, status FROM executor_runs ORDER BY accepted_order")
        assert len(runs) == len(result["runs"])
        assert all(row["id"] == run["runId"] for row, run in zip(runs, result["runs"]))
        assert db.execute("SELECT count(*) FROM session_input_messages WHERE source='USER'").fetchone()[0] == len(runs)
        initial = db.execute("SELECT input_snapshot FROM executor_turns WHERE id='mr-run-1-t1'").fetchone()[0]
        assert "PACK_LOADED" not in initial and "max_pack_bytes" not in initial and "expected.jsonl" not in initial
        seen = db.execute("SELECT exit_code FROM agent_tool_results WHERE tool_call_id='call-run-1-t1-b0'").fetchone()
        assert seen["exit_code"] == 0
        if len(runs) >= 5:
            initial_verifier = db.execute("""
                SELECT input_snapshot FROM verifier_turns WHERE id='vr-verification-call-run-5-t2-b0-t1'
            """).fetchone()[0]
            assert not any(text in initial_verifier for text in ("PACK_LOADED", "max_pack_bytes", "expected.jsonl"))
            published = db.execute("""
                SELECT r.status, r.exit_code FROM agent_tool_results r JOIN agent_tool_calls c ON c.id = r.tool_call_id
                WHERE c.id = 'vcall-verification-call-run-5-t2-b0-t1-b0'
            """).fetchone()
            assert published and published["status"] == "SUCCESS" and published["exit_code"] == 0
        if complete:
            assert len(sessions) == 4 and len(runs) == 20
            assert [sum(run["session_id"] == row["id"] for run in runs) for row in sessions] == [5, 6, 4, 5]
    if complete:
        assert result["status"] == "PASSED" and result["graderStatus"] == "PASSED", result["errors"]
        assert not result["errors"], result["errors"]
        assert result["checkpointGrades"] == {"5": "PASSED", "11": "PASSED", "15": "PASSED"}
        expected = {"5": 5, "11": 11, "15": 15, "final": 20}
        for tag, info in {**result["checkpointPatches"], "final": result["finalPatch"]}.items():
            assert info["runNumber"] == expected[tag] and info["runId"] == f"run-{expected[tag]}"
            assert bench.file_digest(archive / info["path"]) == info["sha256"]
    samples = [json.loads(line) for line in (archive / "resources.jsonl").read_text().splitlines()]
    assert not any(sample["errors"] for sample in samples), samples
    assert any(sample["event"] == "SERVICE_READY" and sample["httpReachable"] for sample in samples)
    assert all(state != "running" for state in samples[-1]["containers"].values())
    report = bench.read_json(archive / "long-report.json")
    assert report == bench.long_report.collect(archive)
    assert report["usage"] == result["trace"]["tokenUsage"]
    assert report["recovery"]["status"] == result["recovery"]["status"]
    assert report["runStability"]["accepted"] == len(result["runs"])
    assert set(report["quality"]) == {"5", "11", "15", "final"}
    if complete:
        assert report["tasks"] == 1 and [session["runCount"] for session in report["sessions"]] == [5, 6, 4, 5]
        assert report["runStability"]["p90CompletedMs"] is not None
        assert all(rule["originMessages"] and rule["inputSnapshots"] for rule in report["memory"]["rules"])
        assert report["memory"]["taskVersions"][0]["version"] == 1
    settings = bench.read_json(archive / "manifest.json")["effectiveServiceConfig"]
    assert settings["execution"]["executorReplyLimit"] == 160 and settings["execution"]["verifierReplyLimit"] == 80
    assert settings["taskMaintenance"]["contextWaitSeconds"] == 0 and settings["taskMaintenance"]["curationTurnLimit"] == 20


def fixed_trial(case, root, mode, *, with_breakpoint=True, abort_at=None, drop_receipts=False, unexpected=False):
    archive = root / mode
    service = root / f"{mode}-service.json"
    model = root / f"{mode}-model.json"
    bench.write_json(model, script(with_breakpoint=with_breakpoint, abort_at=abort_at))
    bench.write_json(service, {"stateDirectory": "unused", "model": {"type": "scripted", "scriptFile": model.name}})
    args = argparse.Namespace(service=service, profile=mode, parallel_cases=1, run_timeout=None,
                              startup_timeout=45, grade_timeout=20, observe=0.01, allow_real_model=False,
                              restart_at_r16=mode in {"hit", "miss", "unexpected"})
    request = bench.request
    await_run = bench.await_run
    dropped = {}
    repeats = []

    def lose_one_response(address, method, path, payload=None):
        response = request(address, method, path, payload)
        if drop_receipts and method == "POST" and (path == "/sessions" or path.endswith("/messages")):
            kind = "session" if path == "/sessions" else "message"
            if kind not in dropped:
                dropped[kind] = (path, payload, response)
                raise TimeoutError("固定测试禁用首次受理回执")
            if payload == dropped[kind][1]:
                assert response == dropped[kind][2]
                repeats.append(kind)
        return response

    def fail_at_r16(process, address, run_id, seconds, **options):
        if unexpected and run_id == "run-16":
            process.kill()
            process.wait(timeout=10)
        return await_run(process, address, run_id, seconds, **options)

    with (patch.object(bench, "request", side_effect=lose_one_response),
          patch.object(bench, "await_run", side_effect=fail_at_r16)):
        result = bench.run_trial(args, case, root, trial_id=mode)
    assert_trial(archive, result, complete=abort_at is None and not unexpected)
    if drop_receipts:
        assert set(dropped) == {"session", "message"} and repeats == ["message"]
        assert result["sessionReceipts"][0]["receiptSource"] == "database"
        assert result["messageReceipts"][0]["attempts"] == 2
    if unexpected:
        assert result["recovery"]["status"] == "UNEXPECTED_EXIT" and result["recovery"]["restarts"] == 0
        assert result["retainedWorkDirectory"] and not (archive / "service-restart.log").exists()
        assert result["checkpointGrades"] == {"5": "PASSED", "11": "PASSED", "15": "PASSED"}
        assert result["graderStatus"] == "NOT_REACHED" and result["finalPatch"]["runNumber"] == 16
        shutil.rmtree(result["retainedWorkDirectory"])
    elif abort_at is not None:
        assert result["status"] == "RUN_ABORTED" and result["runs"][-1]["reason"]
        assert result["checkpointGrades"] == {"5": "PASSED"} and result["graderStatus"] == "NOT_REACHED"
        assert result["finalPatch"]["runNumber"] == abort_at and not result["finalPatch"]["complete"]
    elif mode == "hit":
        restored = result["recovery"]
        assert restored["status"] == "RECOVERED", restored
        assert restored["hit"]["runId"] == "run-16" and restored["followingRunId"] == "run-17"
        assert restored["restarts"] == 1 and restored["oldPid"] != restored["newPid"]
        assert restored["after"]["result"]["status"] == "SUCCESS"
        assert len(restored["before"]["attempts"]) == 1 and len(restored["after"]["attempts"]) == 2
        assert all(restored["checks"].values())
        assert all((archive / file).is_file() for file in (
            "service-restart.log", "recovery/hit", "recovery/before-restart.sqlite",
            "recovery/verifier-copy.tar.gz", "recovery/workspace.diff"))
        generations = bench.read_json(archive / "manifest.json")["serviceGenerations"]
        assert len(generations) == 2 and generations[0]["exitCode"] == 86
        assert generations[1]["address"] == restored["newAddress"]
    else:
        assert result["recovery"]["status"] == ("NOT_HIT" if mode == "miss" else "NOT_INJECTED")
        assert not (archive / "service-restart.log").exists()


def check(case_file, root):
    case = bench.read_case(case_file)
    case["grader"] = fixture_grade(root)
    bench.build_service(offline=True)
    fixed_trial(case, root, "natural", drop_receipts=True)
    fixed_trial(case, root, "hit")
    fixed_trial(case, root, "miss", with_breakpoint=False)
    fixed_trial(case, root, "unexpected", with_breakpoint=False, unexpected=True)
    fixed_trial(case, root, "aborted", abort_at=6)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--case", type=Path, required=True)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    case_file = args.case.resolve(strict=True)
    if args.output is not None:
        output = args.output.resolve()
        output.mkdir(mode=0o700, parents=True)
        check(case_file, output)
    else:
        with tempfile.TemporaryDirectory(prefix="jadecodeii-scb-fixed-") as directory:
            check(case_file, Path(directory))


if __name__ == "__main__":
    main()
