import hashlib
import sqlite3
import sys
import tempfile
import unittest
from contextlib import contextmanager
from pathlib import Path
from unittest.mock import patch

from eval.engine.archive import delivery
from eval.engine.case import read_case
from eval.engine.files import read_json, write_json
from eval.engine.trial import run_trial
from eval.engine.workspace import git
from eval.grading import judge
from eval.reports.trial import report


class ForkFixture:
    """The first request in this trial is the second Run in its native database."""
    name = "jade"

    def __init__(self, abort_at=None):
        self.abort_at = abort_at

    @contextmanager
    def start(self, case, archive, scratch, workspace):
        self.workspace = workspace
        self.db = sqlite3.connect(archive / "trace.sqlite")
        try:
            self.db.executescript("""
                CREATE TABLE executor_runs(id, session_id, status);
                CREATE TABLE session_input_messages(id, original_executor_run_id, session_id, client_request_id, body);
                INSERT INTO executor_runs VALUES ('run-1','s1','COMPLETED');
                INSERT INTO session_input_messages VALUES ('m1','run-1','s1','earlier','other trial');
            """)
            yield self
        finally:
            self.db.close()

    @contextmanager
    def session(self, number):
        self.session_id = f"s{number}"
        yield self

    def submit(self, prompt, receipt, persist):
        number = receipt["number"]
        status = "ABORTED" if number == self.abort_at else "COMPLETED"
        run, message = f"run-{number+1}", f"m{number+1}"
        self.db.execute("INSERT INTO executor_runs VALUES (?,?,?)", (run, self.session_id, status))
        self.db.execute("INSERT INTO session_input_messages VALUES (?,?,?,?,?)",
                        (message, run, self.session_id, receipt["requestId"], prompt))
        self.db.commit()
        receipt["native"] = {"runId": run, "messageId": message, "sessionId": self.session_id,
                             "bodySha256": hashlib.sha256(prompt.encode()).hexdigest(), "evidence": "trace.sqlite"}
        receipt["status"] = status
        (self.workspace / "output").write_text(prompt)
        persist()


class TrialTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        repo = self.root / "starter"
        repo.mkdir()
        git(repo, "init", "-q")
        git(repo, "-c", "user.email=x@y", "-c", "user.name=X", "commit", "-qm", "fixture", "--allow-empty")
        self.path = self.root / "trial"
        grader = self.root / "expect.py"
        grader.write_text("from pathlib import Path\nimport os, sys\n"
                          "n = os.environ['JADECODEII_BENCHMARK_CHECKPOINT']\n"
                          "sys.exit(Path('output').read_text() != ('c' if n == 'final' else 'a'))\n")
        config = self.root / "case.json"
        write_json(config, {"id": "fork", "goal": "fixture", "sessions": [["a", "b"], ["c"]],
                            "gradeAfterRuns": [1], "repository": "starter", "baseCommit": "HEAD",
                            "grader": {"kind": "command", "command": [sys.executable, str(grader)]}})
        self.case = read_case(config)

    def test_fork_and_new_judge(self):
        self.assertEqual(run_trial(self.case, ForkFixture(), self.path)["status"], "PASSED")
        first, last = report(self.path)["stages"]
        self.assertEqual(first["native"]["runId"], "run-2")
        self.assertEqual(last["native"]["sessionId"], "s2")
        self.case["grader"]["command"] = [sys.executable, "-c", "raise SystemExit(1)"]
        new = judge(self.path, "1", self.case, self.root / "new")
        self.assertEqual((new["status"], new["deliveryId"]), ("FAILED", first["deliveryId"]))
        original = read_json(self.path / first["grade"])
        self.assertNotEqual(new["criteria"]["sha256"], original["criteria"]["sha256"])
        self.assertEqual(original["status"], "PASSED")
        with self.assertRaises(FileExistsError):
            judge(self.path, "1", self.case, self.root / "new")

    def test_wrong_run_cannot_be_reported_or_graded(self):
        run_trial(self.case, ForkFixture(), self.path)
        path = self.path / "deliveries/1/delivery.json"
        record = read_json(path)
        record["native"]["runId"] = "run-1"
        write_json(path, record)
        with self.assertRaisesRegex(ValueError, "Conflicting execution"):
            report(self.path)
        with self.assertRaisesRegex(ValueError, "Conflicting execution"):
            judge(self.path, "1", self.case, self.root / "regrade")
        receipt_path = self.path / "messages/1.json"
        receipt = read_json(receipt_path)
        receipt["native"]["runId"] = "run-1"
        write_json(receipt_path, receipt)
        with self.assertRaisesRegex(ValueError, "Native execution evidence"):
            delivery(self.path, "1")

    def test_abort_and_capture_failure(self):
        result = run_trial(self.case, ForkFixture(abort_at=2), self.path)
        self.assertEqual(result["stages"], {"1": "PASSED", "final": "NOT_REACHED"})
        self.assertEqual(result["status"], "RUN_ABORTED")
        self.assertFalse((self.path / "messages/3.json").exists())
        with patch("eval.engine.archive.save_patch", side_effect=OSError("fixture")):
            other = self.root / "capture"
            result = run_trial(self.case, ForkFixture(), other)
        self.assertEqual(result["status"], "INCOMPLETE")
        self.assertEqual(report(other)["stages"][0]["status"], "CAPTURE_ERROR")
        self.assertFalse((other / "messages/2.json").exists())
        self.assertTrue((other / "partial.diff").is_file())

    def test_patch_and_grade_corruption(self):
        run_trial(self.case, ForkFixture(), self.path)
        grade = self.path / "grades/final/grade.json"
        wrong = read_json(grade)
        wrong["deliveryId"] = "other/final"
        write_json(grade, wrong)
        with self.assertRaisesRegex(ValueError, "Grade receipt conflict"):
            report(self.path)
        (self.path / "deliveries/1/patch.diff").write_text("")
        with self.assertRaisesRegex(ValueError, "digest mismatch"):
            judge(self.path, "1", self.case, self.root / "new")

    def test_broken_judge_is_an_error(self):
        self.case["grader"]["command"] = [sys.executable, "-c", "raise SystemExit(3)"]
        result = run_trial(self.case, ForkFixture(), self.path)
        self.assertEqual(result["stages"], {"1": "ERROR", "final": "ERROR"})
        self.assertEqual(result["status"], "INCOMPLETE")
        self.assertEqual(report(self.path)["stages"][0]["grade"], "grades/1/grade.json")

    def test_command_drift_and_unconfirmed_request(self):
        original = ForkFixture.submit
        grader = Path(self.case["grader"]["command"][-1])

        def alter_judge(agent, prompt, receipt, persist):
            original(agent, prompt, receipt, persist)
            if receipt["number"] == 2:
                grader.write_text("raise SystemExit(0)\n")

        with patch.object(ForkFixture, "submit", alter_judge):
            result = run_trial(self.case, ForkFixture(), self.path)
        self.assertEqual(result["stages"], {"1": "ERROR", "final": "ERROR"})
        grade = read_json(self.path / "grades/1/grade.json")
        self.assertIn("changed since the trial", grade["error"])
        with patch.object(ForkFixture, "submit", side_effect=ConnectionError("lost receipt")):
            other = self.root / "interrupted"
            result = run_trial(self.case, ForkFixture(), other)
        message = read_json(other / "messages/1.json")
        self.assertEqual((message["status"], result["status"]), ("UNCONFIRMED", "INCOMPLETE"))
        self.assertTrue(message["requestId"])
        self.assertFalse((other / "messages/2.json").exists())

    def test_swebench_prediction_and_official_receipt(self):
        from eval.engine.files import file_digest
        from eval.reports.batch import report_batch

        dataset = self.root / "dataset.json"
        write_json(dataset, [{"instance_id": "sample", "problem_statement": "fix", "base_commit": self.case["baseCommit"]}])
        self.case["gradeAfterRuns"] = []
        self.case["grader"] = {"kind": "swebench", "datasetFile": str(dataset),
                               "datasetSha256": file_digest(dataset), "instanceId": "sample"}

        def official_fixture(command, directory, log, env, seconds):
            prediction = read_json(directory / "predictions.jsonl")
            self.assertEqual(prediction["instance_id"], "sample")
            self.assertIn("+c", prediction["model_patch"])
            self.assertIn("swebench.harness.run_evaluation", command)
            official = directory / "logs/run_evaluation" / directory.name / "jadecodeii/sample/report.json"
            official.parent.mkdir(parents=True)
            write_json(official, {"sample": {"resolved": True}})
            log.write_text("fixed harness response")
            return 0

        with patch("eval.grading.runner.run_grader", side_effect=official_fixture):
            result = run_trial(self.case, ForkFixture(), self.path)
        self.assertEqual(result["status"], "PASSED")
        batch = report_batch(self.root)
        self.assertEqual(batch["counts"], {"PASSED": 1})
        stage, = batch["trials"][0]["stages"]
        official = self.path / stage["officialReport"]
        write_json(official, {"sample": {"resolved": False}})
        self.assertEqual(report_batch(self.root)["counts"], {"EVIDENCE_ERROR": 1})
