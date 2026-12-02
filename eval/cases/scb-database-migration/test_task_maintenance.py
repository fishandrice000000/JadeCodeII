"""Regression checks for the two observation boundaries and incomplete Task maintenance."""
import json
import sqlite3
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import task_maintenance as maintenance
from prepare_case import bench


def observation(drained=False, failed=False, tokens=30):
    return {"drained": drained, "runFinishedAtMs": 100, "observedAtMs": 110,
            "usageAtRunEnd": {"knownTokens": 25}, "usage": {"knownTokens": tokens},
            "unresolvedFailures": [{"id": "curator-1", "status": "ABORTED"}] if failed else []}


class TaskMaintenanceTest(unittest.TestCase):
    def run_boundary(self, first, final, elapsed):
        with tempfile.TemporaryDirectory() as tmp:
            drain = maintenance.TaskDrain(Path(tmp), 1)
            progress = {"runs": [{}] * 20, "taskId": "task-1"}
            process = Mock()
            process.poll.return_value = None
            with (patch.object(maintenance, "snapshot", side_effect=[first, final]),
                  patch.object(maintenance.time, "monotonic", side_effect=[10, 10, 10 + elapsed])):
                drain.terminal(None, progress)
                drain.finish(None, progress, process)
            return json.loads(drain.path.read_text())

    def test_observed_drain_in_time(self):
        record = self.run_boundary(observation(), observation(True, tokens=45), 0.5)
        self.assertEqual("DRAINED", record["status"])
        self.assertEqual(20, record["tailUsage"]["knownTokens"])

    def test_drained_at_initial_poll(self):
        record = self.run_boundary(observation(True), None, 3)
        self.assertEqual("DRAINED", record["status"])
        self.assertEqual(record["terminal"], record["final"])

    def test_late_drain_remains_pending(self):
        record = self.run_boundary(observation(), observation(True), 1.1)
        self.assertEqual("PENDING", record["status"])
        self.assertTrue(record["final"]["drained"])

    def test_pending_work_and_failed_work_at_timeout(self):
        for failed in (False, True):
            with self.subTest(failed=failed):
                record = self.run_boundary(observation(), observation(failed=failed), 2)
                self.assertEqual("FAILED" if failed else "PENDING", record["status"])
                self.assertFalse(record["final"]["drained"])

    def test_early_abort_has_no_terminal_or_tail(self):
        with tempfile.TemporaryDirectory() as tmp:
            drain = maintenance.TaskDrain(Path(tmp), 5)
            progress = {"runs": [{}], "taskId": "task-1"}
            drain.terminal(None, progress)
            drain.finish(None, progress, None)
            self.assertEqual("NOT_REACHED", drain.record["status"])
            self.assertIsNone(drain.record["tailUsage"])

    def test_keeps_first_comparison_checkpoint_even_when_final_drain_is_later(self):
        with tempfile.TemporaryDirectory() as tmp:
            drain = maintenance.TaskDrain(Path(tmp), 600, 300)
            point = observation()
            point["observedAtMs"] = 300099
            drain.retain_comparison(point)
            self.assertNotIn("comparison", drain.record)
            point = dict(point, observedAtMs=300101)
            drain.retain_comparison(point)
            drain.retain_comparison(dict(point, drained=True, observedAtMs=450100))
            self.assertEqual(point, json.loads(drain.path.read_text())["comparison"])

    def test_early_drain_is_recorded_at_its_real_observation_time(self):
        with tempfile.TemporaryDirectory() as tmp:
            drain = maintenance.TaskDrain(Path(tmp), 300, 300)
            point = observation(drained=True)
            drain.retain_comparison(point)
            self.assertEqual(point, drain.record["comparison"])

    def test_trigger_captures_version_and_usage_in_transaction(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "trace.sqlite"
            with sqlite3.connect(path) as db:
                db.executescript((bench.ROOT / "src/main/resources/sqlite-schema.sql").read_text())
                db.execute("INSERT INTO tasks VALUES ('task-1',1,1)")
                db.execute("INSERT INTO sessions(id, workspace_path, task_id) VALUES ('s','/w','task-1')")
                for number in range(1, 21):
                    db.execute("""
                        INSERT INTO executor_runs(id,session_id,run_no,accepted_order,status,phase,reply_limit,
                                                  authorization_mode,accepted_at,started_at,finished_at)
                        VALUES (?, 's', ?, ?, ?, 'WORK', 20, 'YOLO', 1, 1, ?)
                    """, (f"r{number}", number, number, "RUNNING" if number == 20 else "COMPLETED",
                          None if number == 20 else 2))
            maintenance.install_terminal_capture(path)
            with sqlite3.connect(path) as db:
                db.row_factory = sqlite3.Row
                db.execute("UPDATE executor_runs SET status='COMPLETED', finished_at=2 WHERE id='r20'")
                db.execute("UPDATE tasks SET current_version=2")
                row = db.execute("SELECT * FROM benchmark_r20_terminal").fetchone()
                self.assertEqual(("r20", 1, 0), (row["runId"], row["taskVersion"], row["endedAttempts"]))


if __name__ == "__main__":
    unittest.main()
