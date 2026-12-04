"""用本地 SQLite 和评分夹具核对摘要试次的证据链与编排。"""

import argparse
import csv
import json
import sqlite3
import tempfile
import unittest
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

import benchmark as bench
import benchmark_compaction as compaction
import compaction_window as experiment


def message(text, source="HARNESS"):
    return {"role": "USER", "source": source, "content": [{"type": "text", "text": text}]}


def attempt(db, attempt_id, request_id, purpose, *, executor_turn=None, verifier_turn=None,
            run_id=None, number=1, status="OK", at=100):
    db.execute("""
        INSERT INTO model_attempts(attempt_id, request_id, attempt_no, purpose, executor_turn_id,
                                   verifier_turn_id, executor_run_id, provider, model, started_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, 'opencode-go', 'deepseek-v4.1-flash', ?)
    """, (attempt_id, request_id, number, purpose, executor_turn, verifier_turn, run_id, at))
    tokens = [20, 12, 1, 5] if status == "OK" else [None] * 4
    db.execute("INSERT INTO model_attempt_usage VALUES (?, 'opencode-go', 'deepseek-v4.1-flash', ?, ?, ?, ?, ?, ?)",
               (attempt_id, *tokens, at + 1, status))


def turn(db, run_id, number, input_tokens, *, role="executor", messages=(), started=True):
    request_id = f"{run_id}-t{number}"
    at = (200 if role == "verifier" else 0) + number * 10
    snapshot = json.dumps({"messages": list(messages)}, ensure_ascii=False)
    db.execute(f"INSERT INTO {role}_turns(id,{role}_run_id,turn_no,input_snapshot,attempt_count,created_at) VALUES (?, ?, ?, ?, ?, ?)",
               (request_id, run_id, number, snapshot, int(started), at))
    if started:
        attempt_id = f"{request_id}-a1"
        references = {f"{role}_turn": request_id}
        attempt(db, attempt_id, request_id, role.upper(), at=at + 1, **references)
        db.execute(f"""
            INSERT INTO model_replies(id, {role}_turn_id, attempt_id, content_blocks, evidence_sequence,
                                      input_tokens, committed_at)
            VALUES (?, ?, ?, '[]', ?, ?, ?)
        """, (f"reply-{request_id}", request_id, attempt_id, at, input_tokens, at + 2))
    return request_id


def tool_result(db, call_id, request_id, name, status, sequence):
    db.execute("INSERT INTO agent_tool_calls VALUES (?, ?, 0, ?, ?, '{}')",
               (call_id, f"reply-{request_id}", call_id, name))
    if status:
        db.execute("INSERT INTO agent_tool_results(tool_call_id,status,source,output,evidence_sequence,committed_at) VALUES (?, ?, 'HARNESS', 'tool result', ?, ?)",
                   (call_id, status, sequence, sequence))


def setup_trace(path):
    with closing(sqlite3.connect(path)) as db, db:
        db.execute("PRAGMA foreign_keys = ON")
        db.executescript((bench.ROOT / "src/main/resources/sqlite-schema.sql").read_text(encoding="utf-8"))
        db.execute("INSERT INTO tasks VALUES ('task', 1, 1)")
        db.execute("INSERT INTO task_versions VALUES ('task', 1, 1, 'goal', '[]', '[]', '[]', '', '[]', 1, 1, 1)")
        db.execute("INSERT INTO sessions VALUES ('session', '/tmp/workspace', 'task', 0, 'YOLO')")
        db.execute("""
            INSERT INTO executor_runs(id, session_id, run_no, accepted_order, status, phase, status_reason,
                                      reply_limit, authorization_mode, accepted_at, started_at, finished_at)
            VALUES ('run', 'session', 1, 1, 'COMPLETED', 'VERIFICATION', NULL, 160, 'YOLO', 1, 2, 600)
        """)
    compaction.install_capture(path)


def synthetic_compactions(path):
    with closing(sqlite3.connect(path)) as db, db:
        db.execute("PRAGMA foreign_keys = ON")
        first_appendix = '{"readFiles":["src/A.py"],"writtenFiles":[]}'
        second_appendix = '{"readFiles":[],"writtenFiles":["src/A.py"]}'
        summary = message("上下文摘要:\n保留 SQL 断言\n\n<read-files>\nsrc/A.py\n</read-files>")
        # 一份相同字面的用户输入、一次主动压缩、一次自动压缩，以及发布后未发出的请求。
        one = turn(db, "run", 1, 26, messages=[message(compaction.SUMMARY_PREFIX + "保留 SQL 断言", "USER")])
        turn(db, "run", 2, 70)
        three = turn(db, "run", 3, 105)
        tool_result(db, "request-compact", three, "compact_context", "SUCCESS", 31)
        attempt(db, "g1-a1", "g1", "COMPACTION", executor_turn=one, run_id="run", status="MISSING_COMPLETION")
        attempt(db, "g1-a2", "g1", "COMPACTION", executor_turn=one, run_id="run", number=2)
        db.execute("""
            INSERT INTO context_compaction_summaries(
                session_id, covered_through_executor_turn_id, summary_text, appendix_json)
            VALUES ('session', ?, '保留 SQL 断言', ?)
        """, (one, first_appendix))
        turn(db, "run", 4, 41, messages=[summary])
        five = turn(db, "run", 5, 60, messages=[summary])
        tool_result(db, "failed-request-compact", five, "compact_context", "FAILURE", 51)
        attempt(db, "g2-a1", "g2", "COMPACTION", executor_turn=three, run_id="run")
        db.execute("""
            INSERT INTO context_compaction_summaries(
                session_id, covered_through_executor_turn_id, summary_text, appendix_json)
            VALUES ('session', ?, '保留 SQL 断言', ?) ON CONFLICT(session_id) DO UPDATE SET
            covered_through_executor_turn_id = excluded.covered_through_executor_turn_id,
            summary_text = excluded.summary_text, appendix_json = excluded.appendix_json
        """, (three, second_appendix))
        turn(db, "run", 6, None, messages=[
            message("上下文摘要:\n保留 SQL 断言\n\n<modified-files>\nsrc/A.py\n</modified-files>")], started=False)
        db.execute("""
            INSERT INTO session_input_messages(id, session_id, original_executor_run_id, included_executor_turn_id,
                message_no, source, body, goal_revision, goal_body, client_request_id, evidence_sequence)
            VALUES ('goal-1', 'session', 'run', 'run-t1', 1, 'USER', '/goal goal', 1, 'goal', 'client-1', 1)
        """)
        db.execute("""
            INSERT INTO verifier_runs(id, session_id, executor_run_id, executor_final_reply_id, delivery_goal,
                                      goal_message_id, content_digest, copy_id, copy_path, copy_state, reply_limit,
                                      created_order, status, accepted_at, started_at, finished_at)
            VALUES ('verifier', 'session', 'run', 'reply-run-t4', 'goal', 'goal-1', 'digest', 'copy', '/tmp/copy',
                    'CLEANED', 80, 1, 'COMPLETED', 200, 201, 400)
        """)
        v1 = turn(db, "verifier", 1, 42, role="verifier")
        turn(db, "verifier", 2, 72, role="verifier")
        turn(db, "verifier", 3, 95, role="verifier")
        attempt(db, "vfail-a1", "vfail", "COMPACTION", verifier_turn=v1, run_id="run", status="MISSING_COMPLETION")
        attempt(db, "vok-a1", "vok", "COMPACTION", verifier_turn=v1, run_id="run")
        db.execute("""
            INSERT INTO context_compaction_summaries(
                verifier_run_id, covered_through_verifier_turn_id, summary_text, appendix_json)
            VALUES ('verifier', ?, '验收摘要', '{"readFiles":[],"writtenFiles":[]}')
        """, (v1,))
        turn(db, "verifier", 4, 58, role="verifier",
             messages=[message("验收题面"), message(compaction.SUMMARY_PREFIX + "验收摘要")])
        db.execute("INSERT INTO verifier_reports VALUES ('verifier', 1, 'passed', '[]', 300, 400)")


class CompactionWindowTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))

    def test_publications_and_actual_use_are_scoped_and_match_turn_intervals(self):
        source = self.root / "live.db"
        trace = self.root / "trace.sqlite"
        setup_trace(source)
        synthetic_compactions(source)
        bench.metrics.snapshot(source, trace)
        detail = compaction.collect(trace)
        executor = detail["executor"]
        self.assertTrue(detail["captureInstalled"])
        self.assertEqual(executor["peakInputTokens"], 105)
        self.assertEqual(executor["modelAttempts"], 3)
        self.assertEqual([item["trigger"] for item in executor["generations"]], ["AGENT", "AUTOMATIC"])
        self.assertEqual(executor["generations"][0]["agentToolCallIds"], ["request-compact"])
        self.assertEqual(executor["firstRequest"]["requestId"], "run-t4")
        self.assertEqual(executor["afterFirstRequest"], {"turns": 2, "attemptedTurns": 1, "repliedTurns": 1})
        first, second = executor["publications"]
        self.assertEqual(first["text"], second["text"])
        self.assertEqual(first["appendix"], {"readFiles": ["src/A.py"], "writtenFiles": []})
        self.assertEqual(second["appendix"], {"readFiles": [], "writtenFiles": ["src/A.py"]})
        self.assertEqual([first["coveredThroughTurnId"], second["coveredThroughTurnId"]], ["run-t1", "run-t3"])
        self.assertEqual(second["firstPreparedRequest"]["requestId"], "run-t6")
        self.assertIsNone(second["firstRequest"])
        self.assertIsNone(second["firstReply"])
        verifier, = detail["verifiers"]
        self.assertEqual(verifier["peakInputTokens"], 95)
        self.assertEqual(verifier["modelAttempts"], 2)
        self.assertEqual(verifier["publications"][0]["generationId"], "vok")
        self.assertEqual(verifier["firstRequest"]["requestId"], "verifier-t4")
        self.assertEqual(verifier["afterFirstRequest"], {"turns": 0, "attemptedTurns": 0, "repliedTurns": 0})
        self.assertIn("COMPACTION", {row["purpose"] for row in detail["tokenUsage"]["byProviderModelPurpose"]})

    def test_same_body_with_stale_file_list_does_not_count_as_use(self):
        trace = self.root / "trace.sqlite"
        setup_trace(trace)
        synthetic_compactions(trace)
        with closing(sqlite3.connect(trace)) as db, db:
            db.execute("""
                UPDATE executor_turns SET input_snapshot = (
                    SELECT input_snapshot FROM executor_turns WHERE id = 'run-t5')
                WHERE id = 'run-t6'
            """)
        _, second = compaction.collect(trace)["executor"]["publications"]
        self.assertIsNone(second["firstPreparedRequest"])
        self.assertIsNone(second["firstRequest"])

    def test_report_keeps_unfinished_and_unstarted_trials_and_official_counts(self):
        plan = {"caseId": experiment.CASE_ID, "trials": [
            {"id": name, "group": name[0], "archive": name} for name in experiment.ORDER]}
        bench.write_json(self.root / "plan.json", plan)
        archive = self.root / "A1"
        archive.mkdir()
        setup_trace(archive / "trace.sqlite")
        synthetic_compactions(archive / "trace.sqlite")
        bench.write_json(archive / "result.json", {"status": "TEST_FAILED", "graderStatus": "FAILED",
                                                  "finalPatch": {"complete": True}})
        summary_path = archive / "logs/run_evaluation/A1/jadecodeii" / experiment.CASE_ID / "report.json"
        summary_path.parent.mkdir(parents=True)
        bench.write_json(summary_path, {experiment.CASE_ID: {"resolved": False, "tests_status": {
            "FAIL_TO_PASS": {"success": ["one", "two"], "failure": ["three"]},
            "PASS_TO_PASS": {"success": [str(number) for number in range(100)], "failure": []},
        }}})
        interrupted = self.root / "B1"
        interrupted.mkdir()
        bench.write_json(interrupted / "progress.json", {"runs": [{"runId": "pending", "status": "RUNNING"}]})
        report = experiment.write_report(self.root)
        self.assertEqual([row["id"] for row in report["trials"]], list(experiment.ORDER))
        self.assertEqual(report["groups"]["A"]["executorUsedSummary"], 1)
        self.assertEqual(report["groups"]["A"]["officialPasses"], 0)
        self.assertEqual(report["groups"]["B"]["summaryContinuation"], "UNKNOWN")
        trial = report["trials"][0]
        self.assertEqual(trial["runElapsedMs"], 599)
        self.assertEqual(trial["official"]["scores"]["FAIL_TO_PASS"], {"passed": 2, "failed": 1, "expected": 3})
        self.assertTrue((self.root / trial["detail"]).is_file())
        self.assertEqual(report["trials"][1]["status"], "UNFINISHED")
        self.assertEqual(report["trials"][1]["runStatus"], "RUNNING")
        self.assertEqual(report["trials"][2]["status"], "NOT_STARTED")
        with (self.root / "compaction-summary.csv").open(encoding="utf-8", newline="") as output:
            rows = list(csv.DictReader(output))
        self.assertEqual(len(rows), 6)
        self.assertEqual(rows[0]["target_passed"], "2")
        self.assertEqual(rows[0]["regression_passed"], "100")
        self.assertEqual(rows[1]["executor_summary_publications"], "")

    def test_schedule_uses_one_pinned_case_and_no_run_timeout(self):
        batch = self.root / "batch"
        args = argparse.Namespace(batch=batch, offline=True, credentials_service=None, grade_timeout=20,
                                  allow_real_model=True)
        image = "sha256:" + "c" * 64
        case = {"id": experiment.CASE_ID, "image": "django:local"}
        with patch.object(experiment, "inspect_plan", return_value=(case, {"caseId": experiment.CASE_ID})), \
                patch.object(experiment, "image_identity", return_value=image), \
                patch.dict("os.environ", {"OPENCODE_GO_API_KEY": "offline-fixture"}), \
                patch.object(bench, "run_trial", return_value={"errors": [], "graderStatus": "FAILED"}) as run:
            self.assertEqual(experiment.run_batch(args), 0)
        jobs = bench.read_json(batch / "plan.json")["trials"]
        self.assertEqual(run.call_count, 6)
        for job, call in zip(jobs, run.call_args_list, strict=True):
            options, trial_case, directory = call.args
            self.assertIsNone(options.run_timeout)
            self.assertEqual(options.service.name, experiment.profile_path(job["group"]).name)
            self.assertEqual(trial_case["image"], image)
            self.assertEqual(directory, batch)
            self.assertEqual(call.kwargs["trial_id"], job["archive"])
            self.assertIs(call.kwargs["prepare_trace"], compaction.install_capture)
        self.assertEqual([job["id"] for job in jobs], list(experiment.ORDER))
        self.assertEqual(len({job["archive"] for job in jobs}), 6)

    def test_reports_zero_coverage_only_when_executor_evidence_exists(self):
        rows = []
        for name in ("B1", "B2", "B3"):
            archive = self.root / name
            archive.mkdir()
            setup_trace(archive / "trace.sqlite")
            bench.write_json(archive / "result.json", {"status": "TEST_FAILED", "graderStatus": "FAILED"})
            job = {"id": name, "group": "B", "archive": name}
            rows.append(experiment.collect_trial(self.root, job))
        report = experiment.group_summary(rows)
        self.assertEqual(report["summaryContinuation"], "UNCOVERED")
        self.assertEqual(report["executorUsedSummary"], 0)
        self.assertEqual(report["officialPasses"], 0)
        self.assertEqual(report["withOfficialReport"], 0)


if __name__ == "__main__":
    unittest.main()
