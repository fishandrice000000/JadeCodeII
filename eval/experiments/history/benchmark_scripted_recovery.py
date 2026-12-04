#!/usr/bin/env python3
"""固定脚本驱动 file_backup 的自然基线和跨进程故障对照。"""

import argparse
import json
import sqlite3
from contextlib import closing
from functools import partial
from pathlib import Path

import benchmark as bench
import benchmark_metrics as metrics
from benchmark_recovery import call_evidence, recovery_checks
from recovery_schedule import Crash, ScheduledRestart
from test_scb_file_backup import DELIVERIES, fixture_grade, reply, script, tool, verify


DECISION = "keep-existing-archives-27841"
DECISION_FILE = "recovery-decision.txt"
SUMMARY = "R11 已写入第二阶段交付，接下来提交验收。"
WRITE = "call-run-5-t1-b0"
ENDPOINT = "mr-run-11-t2"
VERIFIER = "vcall-verification-reply-run-16-t2-t1-b0"
CRASHES = (
    Crash(5, "AFTER_FILE_WRITE_BEFORE_RESULT_COMMIT", WRITE),
    Crash(5, "BEFORE_RECOVERED_TOOL_RESULT_COMMIT", WRITE, during_restart=True),
    Crash(11, "BEFORE_CONTEXT_SUMMARY_COMMIT", ENDPOINT),
    Crash(16, "AFTER_VERIFIER_TOOL_START_BEFORE_RESULT_COMMIT", VERIFIER),
)


def model_script(smoke):
    model = script()
    requests = model["requests"]
    if smoke:
        return model
    requests["mr-run-1-t3"] = requests["mr-run-1-t2"]
    requests["mr-run-1-t2"] = tool("write_file", path=DECISION_FILE, content=DECISION + "\n")
    requests["mr-run-11-t3"] = requests["mr-run-11-t2"]
    requests["mr-run-11-t2"] = tool("compact_context")
    requests["compact-session-2-" + ENDPOINT] = reply({"type": "text", "text": SUMMARY})
    requests["vr-verification-reply-run-11-t3-t1"] = verify(True)
    requests["mr-run-20-t3"] = requests["mr-run-20-t2"]
    requests["mr-run-20-t2"] = requests["mr-run-20-t1"]
    requests["mr-run-20-t1"] = tool("read_file", path=DECISION_FILE)
    requests["vr-verification-reply-run-20-t3-t1"] = verify(True)
    del requests["vr-verification-reply-run-11-t2-t1"]
    del requests["vr-verification-reply-run-20-t2-t1"]
    return model


GATE_VALUES = ("上下文摘要:\n" + SUMMARY, "\n\n<modified-files>\ndelivery-11.txt\n</modified-files>",
               DECISION_FILE, DECISION, "状态: SUCCESS（来源: WORKER）\n")
INPUT_FAILURES = """
    WITH expected(body, appendix, path, decision, success) AS (VALUES ({})),
         summaries AS (
            SELECT t.*, json_extract(t.input_snapshot, '$.messages[1].content[0].text') AS rendered
            FROM executor_turns t
            WHERE t.id = 'mr-run-11-t3'
         )
    SELECT t.executor_run_id AS runId, t.id AS turnId,
           'R11 摘要正文或独立 modified-files 清单缺失，预期含 delivery-11.txt' AS missing,
           t.input_snapshot AS inputSnapshot
    FROM summaries t, expected e
    WHERE NOT coalesce(json_extract(t.input_snapshot, '$.messages[1].role') = 'USER'
                       AND json_extract(t.input_snapshot, '$.messages[1].source') = 'HARNESS'
                       AND json_extract(t.input_snapshot, '$.messages[1].content[0].type') = 'text'
                       AND t.rendered = e.body || e.appendix, 0)
    UNION ALL
    SELECT t.executor_run_id, t.id, 'R20 缺少上一 Turn 对 recovery-decision.txt 的成功读取及原决策正文',
           t.input_snapshot
    FROM executor_turns t, expected e
    WHERE t.id = 'mr-run-20-t2' AND NOT EXISTS (
        SELECT 1
        FROM executor_turns previous
        JOIN model_replies reply ON reply.executor_turn_id = previous.id
        JOIN agent_tool_calls call ON call.model_reply_id = reply.id
        JOIN agent_tool_results result ON result.tool_call_id = call.id
        JOIN json_each(t.input_snapshot, '$.messages') assistant
        JOIN json_each(assistant.value, '$.content') sent
        JOIN json_each(t.input_snapshot, '$.messages') recipient ON recipient.key = assistant.key + 1
        JOIN json_each(recipient.value, '$.content') received
        WHERE previous.id = 'mr-run-20-t1'
          AND previous.executor_run_id = t.executor_run_id AND previous.turn_no = t.turn_no - 1
          AND call.tool_name = 'read_file' AND json_extract(call.arguments_json, '$.path') = e.path
          AND result.status = 'SUCCESS' AND result.source = 'WORKER'
          AND instr(char(10) || result.output || char(10), char(10) || e.decision || char(10)) > 0
          AND json_extract(assistant.value, '$.role') = 'ASSISTANT'
          AND json_extract(sent.value, '$.type') = 'tool_call'
          AND json_extract(sent.value, '$.name') = call.tool_name
          AND json_extract(sent.value, '$.providerCallId') = call.provider_call_id
          AND json_extract(sent.value, '$.arguments.path') = e.path
          AND json_extract(recipient.value, '$.role') = 'USER'
          AND json_extract(received.value, '$.type') = 'tool_result'
          AND json_extract(received.value, '$.providerCallId') = call.provider_call_id
          AND json_extract(received.value, '$.content') = e.success || result.output
    )
"""


def install_input_checks(database):
    # 保留请求快照供父进程取证。登记模型尝试是单独事务，阻断它即可避免脚本回复绕过输入门槛。
    with closing(sqlite3.connect(database)) as db, db:
        values = db.execute("SELECT quote(?), quote(?), quote(?), quote(?), quote(?)", GATE_VALUES).fetchone()
        db.execute("CREATE VIEW scripted_recovery_input_failures AS " + INPUT_FAILURES.format(", ".join(values)))
        db.execute("""
            CREATE TRIGGER scripted_recovery_check_input BEFORE INSERT ON model_attempts
            WHEN EXISTS (
                SELECT 1 FROM scripted_recovery_input_failures WHERE turnId = NEW.executor_turn_id
            )
            BEGIN SELECT RAISE(ABORT, '固定恢复场的输入缺少预期证据'); END
        """)


def check_input(database, archive, run_id):
    if run_id not in {"run-11", "run-20"}:
        return
    with closing(metrics.open_trace(database)) as db:
        failures = metrics.rows(db, "SELECT * FROM scripted_recovery_input_failures WHERE runId = ?", run_id)
    if failures:
        for failure in failures:
            failure["inputSnapshot"] = json.loads(failure["inputSnapshot"])
        bench.write_json(archive / "input-failure.json", failures)
        raise bench.TrialCheckFailed(f"{failures[0]['missing']}，详见 input-failure.json")


def tool_state(database, call):
    with closing(metrics.open_trace(database)) as db:
        attempts = metrics.rows(db, """
            SELECT attempt_no, sandbox_id, started_at FROM agent_tool_attempts WHERE tool_call_id = ?
            ORDER BY attempt_no
        """, call)
        results = metrics.rows(db, "SELECT status, source FROM agent_tool_results WHERE tool_call_id = ?", call)
    return attempts, results


def write_in_patch(path):
    if not path.is_file():
        return False
    text = path.read_text(encoding="utf-8")
    target = "a/delivery-5.txt b/delivery-5.txt"
    sections = [section.splitlines() for section in text.split("\ndiff --git ")]
    matches = [lines for lines in sections if lines and lines[0].removeprefix("diff --git ") == target]
    expected = ["--- /dev/null", "+++ b/delivery-5.txt", "@@ -0,0 +1 @@", "+R5"]
    return (len(matches) == 1 and len(matches[0]) == 7 and matches[0][1] == "new file mode 100644"
            and matches[0][3:] == expected and text.endswith("\n"))


def old_containers_at_run_end(trial, hit, registrations):
    resources = trial / "resources.jsonl"
    terminal_at = hit.get("terminalObservedAtMs")
    if not resources.is_file() or terminal_at is None:
        return {}
    # 只采信原 Run 终态后的直接采样，后续 Run 或整场清理不能补足这里的证据。
    with resources.open(encoding="utf-8") as stream:
        observed = next((sample.get("containers", {}) for sample in map(json.loads, stream)
                         if sample["atMs"] >= terminal_at
                         and sample["event"] == "RUN_TERMINAL" and sample.get("runId") == hit["runId"]), {})
    return {env["container_name"]: observed.get(env["container_name"]) for env in registrations}


def audit(result, trial, crashes, expected_runs):
    recovery = result["recovery"]
    hits = recovery.get("hits", [])
    database = trial / "trace.sqlite"
    checks = {
        "allRunsCompleted": len(result["runs"]) == expected_runs and all(
            run.get("status") == "COMPLETED" for run in result["runs"]),
        "stagedDelivery": result["graderStatus"] == "PASSED" and result["checkpointGrades"] == {
            str(n): "PASSED" for n in (5, 11, 15) if n < expected_runs
        },
        "scheduledExits": recovery["restarts"] == len(crashes) and [
            (hit["runNumber"], hit["point"], hit["subjectId"]) for hit in hits
        ] == [(crash.run_number, crash.point, crash.subject) for crash in crashes],
        "driverErrorsAbsent": result["status"] == "PASSED" and not result["errors"],
    }
    if database.is_file():
        with closing(metrics.open_trace(database)) as db:
            checks["sqliteIntegrity"] = (db.execute("PRAGMA integrity_check").fetchone()[0] == "ok"
                                         and db.execute("PRAGMA foreign_key_check").fetchone() is None)
            runs_per_session = [row[0] for row in db.execute("""
                SELECT count(*) FROM executor_runs GROUP BY session_id ORDER BY min(accepted_order)
            """)]
            session_count, task_count, workspace_count = db.execute("""
                SELECT count(*), count(DISTINCT task_id), count(DISTINCT workspace_path) FROM sessions
            """).fetchone()
            expected_sessions = [5, 6, 4, 5] if expected_runs == 20 else [expected_runs]
            checks["taskShape"] = (runs_per_session == expected_sessions
                                   and (session_count, task_count, workspace_count) == (len(expected_sessions), 1, 1))
            if expected_runs == 20:
                checks["followupInputsPresent"] = db.execute("""
                    SELECT count(*) FROM executor_turns WHERE id IN ('mr-run-11-t3', 'mr-run-20-t2')
                """).fetchone()[0] == 2
                checks["followupInputsVerified"] = (checks["followupInputsPresent"] and not db.execute(
                    INPUT_FAILURES.format(", ".join("?" for _ in GATE_VALUES)), GATE_VALUES
                ).fetchone())
                summary = db.execute("""
                    SELECT summary_text = ? AND EXISTS (
                        SELECT 1 FROM json_each(appendix_json, '$.writtenFiles') WHERE value = 'delivery-11.txt'
                    )
                    FROM context_compaction_summaries WHERE covered_through_executor_turn_id = ?
                """, (SUMMARY, ENDPOINT)).fetchone()
                checks["structuredSummary"] = summary is not None and summary[0] == 1
    else:
        checks["sqliteIntegrity"] = False
    if crashes and checks["scheduledExits"] and database.is_file():
        before_write, before_reconcile, *later_hits = [trial / hit["evidence"] for hit in hits]
        initial, before_result = tool_state(before_write / "before-restart.sqlite", WRITE)
        repeated, repeated_result = tool_state(before_reconcile / "before-restart.sqlite", WRITE)
        final, final_result = tool_state(database, WRITE)
        checks["writeReconciledOnce"] = (len(initial) == 1 and initial == repeated == final
                                         and not before_result and not repeated_result
                                         and final_result == [{"status": "SUCCESS", "source": "RECONCILIATION"}])
        patches = [folder / "workspace.diff" for folder in (before_write, before_reconcile)]
        checks["writeSurvivedBothCrashes"] = (all(map(write_in_patch, patches))
                                               and bench.file_digest(patches[0]) == bench.file_digest(patches[1]))
        if later_hits:
            before_summary, before_verification = later_hits
            with closing(metrics.open_trace(before_summary / "before-restart.sqlite")) as db:
                checks["uncommittedSummaryRolledBack"] = db.execute("""
                    SELECT count(*) FROM context_compaction_summaries WHERE covered_through_executor_turn_id = ?
                """, (ENDPOINT,)).fetchone()[0] == 0
            old = call_evidence(before_verification / "before-restart.sqlite", VERIFIER)
            new = call_evidence(database, VERIFIER)
            stopped = old_containers_at_run_end(trial, hits[-1], old["registrations"])
            verified = recovery_checks(old, new, {
                "copySeparate": not Path(old["copyPath"]).is_relative_to(Path(old["workspace"])),
                "oldContainersAtRunEnd": stopped,
            })
            checks["verifierResumed"] = (
                all(verified.values())
                and old["result"] is None and len(old["attempts"]) == 1 and len(new["attempts"]) == 2
                and new["result"] is not None and new["result"]["status"] == "SUCCESS"
            )
    return checks


def run(case_file, archive, mode):
    case = bench.read_case(case_file)
    if case["id"] != "scb-file-backup" or [len(group) for group in case["sessions"]] != [5, 6, 4, 5]:
        raise ValueError("需要已准备的 file_backup 4 Session / 20 Run 配置")
    smoke = mode == "smoke"
    if smoke:
        case["sessions"] = case["sessions"][:1]
        case["gradeAfterRuns"] = []
    case["goalRuns"] = [run for run in DELIVERIES if run <= bench.run_count(case)]
    case["grader"] = fixture_grade(archive, 5 if smoke else 20)
    model = archive / "model.json"
    service = archive / "service.json"
    bench.write_json(model, model_script(smoke))
    bench.write_json(service, {"stateDirectory": "unused", "model": {"type": "scripted", "scriptFile": model.name},
                               "execution": {"retainedCompleteTurns": 0}})
    bench.build_service(offline=True)
    receipt = {}
    modes = ("baseline", "faults") if mode == "both" else (mode,)
    for name in modes:
        crashes = () if name == "baseline" else CRASHES[:2] if smoke else CRASHES
        args = argparse.Namespace(service=service, profile=name, parallel_cases=1, run_timeout=None,
                                  startup_timeout=45, grade_timeout=20, observe=0.1, allow_real_model=False,
                                  restart_at_r16=False)
        result = bench.run_trial(args, case, archive, trial_id=name,
                                 prepare_trace=None if smoke else install_input_checks,
                                 check_run=None if smoke else check_input,
                                 fault_factory=partial(ScheduledRestart, crashes=crashes) if crashes else None)
        checks = audit(result, archive / name, crashes, 5 if smoke else 20)
        receipt[name] = {"passed": all(checks.values()), "checks": checks}
        bench.write_json(archive / "acceptance.json", receipt)
    if mode == "both" and all(item["passed"] for item in receipt.values()):
        artifacts = ("checkpoints/5.diff", "checkpoints/11.diff", "checkpoints/15.diff", "patch.diff")
        comparison = {artifact: bench.file_digest(archive / "baseline" / artifact)
                      == bench.file_digest(archive / "faults" / artifact) for artifact in artifacts}
        receipt["comparison"] = {"passed": all(comparison.values()), "checks": comparison}
        bench.write_json(archive / "acceptance.json", receipt)
    return all(item["passed"] for item in receipt.values())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--case", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--mode", choices=("baseline", "faults", "both", "smoke"), default="both")
    args = parser.parse_args()
    case = args.case.resolve(strict=True)
    output = args.output.resolve()
    output.mkdir(mode=0o700, parents=True)
    return 0 if run(case, output, args.mode) else 1


if __name__ == "__main__":
    raise SystemExit(main())
