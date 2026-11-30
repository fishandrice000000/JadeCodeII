#!/usr/bin/env python3
"""用真实 Worker 和归档反例复验 Verifier 固定补丁对照，模型一律使用固定回复。"""

import argparse
import json
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import uuid
from contextlib import closing
from pathlib import Path
from unittest.mock import Mock, patch

import benchmark as bench
import benchmark_verifier_replay as replay


DRIVER = bench.EVAL / "benchmark_verifier_replay.py"
CURRENT = "A1-1-current"
INDEPENDENT = "A1-1-independent"
WRITE_PROBE = ("printf '\\n# verifier replay probe\\n' >> backup_scheduler.py "
               "&& grep -q '^# verifier replay probe$' backup_scheduler.py")


def cli(log, *args):
    result = subprocess.run([sys.executable, "-B", str(DRIVER), *map(str, args)],
                            check=False, text=True, capture_output=True)
    log.write_text(result.stdout + result.stderr, encoding="utf-8")
    return result.returncode


def modified_copy(command, preflight, output, plan):
    candidate = replay.candidate_input(preflight, "A1")
    trial = next(trial for trial in plan["trials"] if trial["id"] == CURRENT)
    settings = {**replay.run_identity(plan, "offline"), "batchId": uuid.uuid4().hex}
    archive = output / "modified-copy"
    fixed = replay.model_script(candidate, "current", True)
    requests = fixed["requests"]
    prefix = "vr-verification-call-run-1-t1-b0-t"
    requests[prefix + "3"] = requests[prefix + "2"]
    requests[prefix + "2"] = replay.script_tool(
        "shell", command=replay.WORKER_CHECK + " && ! grep -q '^# verifier replay probe$' backup_scheduler.py")
    requests[prefix + "1"] = replay.script_tool("shell", command=WRITE_PROBE)
    with patch.object(replay, "model_script", return_value=fixed):
        assert replay.run_trial(command, preflight, trial, bench.read_json(preflight / "case.json"),
                                archive, settings, timeout=90)
    with closing(replay.metrics.open_trace(archive / "trace.sqlite")) as trace:
        results = trace.execute("""
            SELECT r.exit_code, r.output FROM agent_tool_results r
            JOIN agent_tool_calls c ON c.id = r.tool_call_id
            WHERE c.tool_name = 'shell' AND json_extract(c.arguments_json, '$.command') = ?
        """, (WRITE_PROBE,)).fetchall()
    result, = results
    assert result["exit_code"] and "read-only file system" in result["output"].lower()
    return {"exitCode": result["exit_code"], "output": result["output"], "archive": str(archive)}


def history_swap(preflight, output):
    a1, a3 = (Path(replay.candidate_input(preflight, name)["origin"]["directory"]) for name in ("A1", "A3"))
    swapped = output / "wrong-history"
    swapped.mkdir()
    for filename in ("manifest.json", "result.json", "patch.diff"):
        (swapped / filename).symlink_to(a1 / filename)
    (swapped / "trace.sqlite").symlink_to(a3 / "trace.sqlite")
    material = output / "wrong-history-preflight"
    log = output / "wrong-history.log"
    code = cli(log, "check", "--case", preflight / "case.json", "--a1", swapped, "--a3", a3,
               "--control-patch", preflight / "inputs/REF/patch.diff", "--output", material)
    assert code == 2 and "A1 的历史 trace.sqlite" in log.read_text()
    assert not (material / "inputs").exists()
    return {"exitCode": code, "trialMaterialsCreated": False}


def clone_batch(source, target, plan):
    target.mkdir()
    shutil.copyfile(source / "case.json", target / "case.json")
    shutil.copytree(source / "inputs", target / "inputs")
    shutil.copytree(source / "smoke", target / "smoke" if plan["modelSource"] == "offline" else target,
                    dirs_exist_ok=True)
    bench.write_json(target / "plan.json", plan)


def edit_snapshot(trace, turn, edit):
    with closing(sqlite3.connect(trace)) as db, db:
        identifier, payload = db.execute(
            "SELECT id, input_snapshot FROM verifier_turns WHERE turn_no = ?", (turn,)
        ).fetchone()
        snapshot = json.loads(payload)
        edit(snapshot)
        db.execute("UPDATE verifier_turns SET input_snapshot = ? WHERE id = ?",
                   (json.dumps(snapshot, ensure_ascii=False), identifier))


def initial_leak(preflight, output, plan):
    findings = {}
    criteria = replay.candidate_input(preflight, "A1")["criteria"][0]
    for kind in ("system", "block"):
        batch = output / f"initial-{kind}-leak"
        clone_batch(preflight, batch, plan)
        trace = batch / "smoke" / INDEPENDENT / "trace.sqlite"
        def append_hint(snapshot):
            if kind == "system":
                snapshot["systemInstructions"] += "\n" + criteria
            else:
                snapshot["messages"][0]["content"].append({"type": "text", "text": criteria})

        edit_snapshot(trace, 1, append_hint)
        code = cli(batch / "report.log", "report", batch, "--offline")
        rows = bench.read_json(batch / "comparison.json")["trials"]
        invalid, = (row for row in rows if row["status"] == "INVALID_EVIDENCE")
        assert code == 2 and invalid["id"] == INDEPENDENT and "初判输入" in invalid["errors"][0]
        findings[kind] = {"exitCode": code, "invalidTrial": invalid["id"]}
    return findings


def delivery_leak(preflight, output, plan):
    batch = output / "delivery-leak"
    clone_batch(preflight, batch, plan)
    for trial_id, turn, message in ((CURRENT, 1, 0), (INDEPENDENT, 2, 2)):
        def append_hint(snapshot):
            snapshot["messages"][message]["content"].append(
                {"type": "text", "text": "检查零值字段与不同 tar 格式。"})

        edit_snapshot(batch / "smoke" / trial_id / "trace.sqlite", turn, append_hint)
    code = cli(batch / "report.log", "report", batch, "--offline")
    rows = bench.read_json(batch / "comparison.json")["trials"]
    invalid = [row for row in rows if row["status"] == "INVALID_EVIDENCE"]
    assert code == 2 and {row["id"] for row in invalid} == {CURRENT, INDEPENDENT}
    assert all("正式验收消息" in row["errors"][0] for row in invalid)
    reported = sum(row["status"] == "REPORTED" for row in rows)
    assert reported == 12
    return {"exitCode": code, "invalidTrials": sorted(row["id"] for row in invalid), "reported": reported}


def cleanup_wait(command, preflight, output, plan):
    batch = output / "cleanup-timeout"
    clone_batch(preflight, batch, plan)
    trial = next(trial for trial in plan["trials"] if trial["id"] == CURRENT)
    settings = replay.run_identity(plan, "offline")
    service_address = bench.service_address

    def hold_cleanup_record(process, log, timeout):
        address = service_address(process, log, timeout)
        config = bench.read_json(Path(process.args[-4]))
        database = Path(config["stateDirectory"]) / "jadecodeii.db"
        with closing(sqlite3.connect(database)) as db, db:
            db.execute("""
                CREATE TRIGGER hold_cleanup_record BEFORE UPDATE OF copy_state ON verifier_runs
                WHEN NEW.copy_state = 'CLEANED'
                BEGIN SELECT RAISE(IGNORE); END
            """)
        return address

    archive = output / "pending-copy-trial"
    with (patch.object(bench, "service_address", side_effect=hold_cleanup_record),
          patch.object(replay, "CLEANUP_TIMEOUT_SECONDS", 0.5)):
        completed = replay.run_trial(command, preflight, trial, bench.read_json(preflight / "case.json"),
                                     archive, settings, timeout=90)
    saved = bench.read_json(archive / "result.json")
    assert not completed and saved["status"] == "REPORTED" and saved["report"]["passed"]
    assert saved["copyCleanupStatus"] == "PENDING_CLEANUP" and saved["cleanupWaitOutcome"] == "TIMEOUT"
    shutil.copytree(archive, batch / "smoke" / CURRENT, dirs_exist_ok=True)
    code = cli(batch / "report.log", "report", batch, "--offline")
    rows = bench.read_json(batch / "comparison.json")["trials"]
    assert code == 2 and all(row["status"] == "REPORTED" for row in rows)
    pending, = (row for row in rows if row["copyCleanupStatus"] == "PENDING_CLEANUP")
    assert pending["id"] == CURRENT and pending["report"] == saved["report"]
    assert pending["cleanupWaitOutcome"] == "TIMEOUT"

    delayed = output / "delayed-cleanup.sqlite"
    shutil.copyfile(archive / "trace.sqlite", delayed)
    with closing(sqlite3.connect(delayed)) as db, db:
        db.execute("DROP TRIGGER hold_cleanup_record")
        run_id, = db.execute("SELECT executor_run_id FROM verifier_runs").fetchone()

    def finish_cleanup(_seconds):
        with closing(sqlite3.connect(delayed)) as db, db:
            db.execute("UPDATE verifier_runs SET copy_state = 'CLEANED'")

    process = Mock()
    process.poll.return_value = None
    with patch.object(replay.time, "sleep", side_effect=finish_cleanup) as sleep:
        observation = replay.await_verifier(process, delayed, run_id, timeout=0)
    sleep.assert_called_once()
    assert observation == "OBSERVED_CLEANED"

    late = output / "cleanup-late"
    clone_batch(preflight, late, plan)
    late_trial = late / "smoke" / CURRENT
    shutil.copytree(archive, late_trial, dirs_exist_ok=True)
    shutil.copyfile(delayed, late_trial / "trace.sqlite")
    late_result = {**saved, "copyCleanupStatus": "CLEANED"}
    bench.write_json(late_trial / "result.json", late_result)
    assert not replay.trial_complete(late_result)
    late_code = cli(late / "report.log", "report", late, "--offline")
    late_rows = bench.read_json(late / "comparison.json")["trials"]
    assert late_code == 2 and all(row["status"] == "REPORTED" for row in late_rows)
    late_row = next(row for row in late_rows if row["id"] == CURRENT)
    assert late_row["report"] == saved["report"] and late_row["copyCleanupStatus"] == "CLEANED"
    assert late_row["cleanupWaitOutcome"] == "TIMEOUT"
    return {"exitCode": code, "pendingTrial": pending["id"], "reportPreserved": True,
            "timeoutState": pending["copyCleanupStatus"], "delayedCleanupOutcome": observation,
            "lateExitCode": late_code, "lateFinalState": late_row["copyCleanupStatus"]}


def scripted_as_real(preflight, output, plan):
    code = cli(output / "offline-as-real.log", "report", preflight)
    assert code == 2
    batch = output / "relabeled-offline"
    real = {**plan, "batchId": uuid.uuid4().hex, "modelSource": "real"}
    clone_batch(preflight, batch, real)
    # 将外层回执改成正式身份，SQLite 仍保存测试进程实际使用的固定回复路径。
    for trial in real["trials"]:
        for name in ("trial.json", "result.json"):
            path = batch / trial["id"] / name
            bench.write_json(path, {**bench.read_json(path), "batchId": real["batchId"], "modelSource": "real"})
    result = cli(batch / "report.log", "report", batch)
    rows = bench.read_json(batch / "comparison.json")["trials"]
    assert result == 2 and len(rows) == 14
    assert all(row["status"] == "INVALID_EVIDENCE" and "Trace 的批次身份" in row["errors"][0] for row in rows)
    return {"offlineAsRealExitCode": code, "relabeledExitCode": result, "rejectedTrials": len(rows)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--preflight", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    preflight = args.preflight.resolve(strict=True)
    output = args.output.resolve()
    plan = bench.read_json(preflight / "plan.json")
    assert bench.read_json(preflight / "receipt.json")["status"] == "PASSED"
    output.mkdir(mode=0o700, parents=True)
    assert cli(output / "offline-report.log", "report", preflight, "--offline") == 0
    rows = bench.read_json(preflight / "comparison.json")["trials"]
    assert len(rows) == 14 and all(row["status"] == "REPORTED" and row["copyCleanupStatus"] == "CLEANED"
                                   for row in rows)
    receipt = {
        "offlineReported": len(rows),
        "offlineCleaned": len(rows),
        "historySwap": history_swap(preflight, output),
        "initialLeak": initial_leak(preflight, output, plan),
        "scriptedAsReal": scripted_as_real(preflight, output, plan),
        "deliveryLeak": delivery_leak(preflight, output, plan),
    }
    with tempfile.TemporaryDirectory(prefix="jadecodeii-verifier-negative-build-") as build:
        command = replay.build(Path(build))
        receipt["modifiedCopy"] = modified_copy(command, preflight, output, plan)
        receipt["cleanupWait"] = cleanup_wait(command, preflight, output, plan)
    bench.write_json(output / "acceptance.json", receipt)
    print("14 场离线报告与清理可复算，证据反例及清理等待通过复验。")


if __name__ == "__main__":
    main()
