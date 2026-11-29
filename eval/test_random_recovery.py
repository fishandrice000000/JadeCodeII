#!/usr/bin/env python3
"""用可控时钟及固定模型检查随机终止和恢复的评测链路。"""

import argparse
import random
import signal
import sqlite3
import unittest
from contextlib import closing
from functools import partial
from pathlib import Path
from subprocess import Popen
from tempfile import TemporaryDirectory
from unittest.mock import Mock, patch

import benchmark as bench
from benchmark_compaction import install_capture
from random_restart import RandomRestart
from test_scb_file_backup import CHECK_VISIBLE, fixture_grade, script, tool


class ManualTimer:
    def __init__(self, delay, callback, args):
        self.delay, self.callback, self.args = delay, callback, args

    def start(self):
        pass

    def cancel(self):
        pass

    def join(self):
        pass


class ScheduleTest(unittest.TestCase):
    def setUp(self):
        scratch = TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        root = Path(scratch.name)
        self.clock = 0
        self.db = root / "test.sqlite"
        with sqlite3.connect(self.db) as db:
            db.executescript("CREATE TABLE executor_runs(id TEXT, finished_at INTEGER);"
                             "INSERT INTO executor_runs VALUES('r1', NULL), ('r2', NULL), ('r3', NULL)")
        self.fault = RandomRestart(root, root, self.db, interval=(8, 12), seed=42,
                                   clock=lambda: self.clock, wall_clock=lambda: 100_000 + round(self.clock * 1000),
                                   timer_factory=self.timer)
        self.process = Mock(spec=Popen, pid=321)
        self.process.poll.return_value = None
        for name, value in (("os.pidfd_open", 3), ("os.close", None), ("signal.pidfd_send_signal", None)):
            mocked = patch(f"random_restart.{name}", return_value=value)
            self.addCleanup(mocked.stop)
            method = mocked.start()
            if name.startswith("signal"):
                self.signal = method

    def timer(self, *args):
        self.scheduled = ManualTimer(*args)
        return self.scheduled

    def watch(self, number, accepted=None):
        receipt = {"runId": f"r{number}", "runNumber": number,
                   "acceptedAtMs": self.fault.wall_clock() if accepted is None else accepted}
        return self.fault.watch(self.process, receipt)

    def finish(self, number, seconds):
        with sqlite3.connect(self.db) as db:
            db.execute("UPDATE executor_runs SET finished_at=? WHERE id=?",
                       (100_000 + round(seconds * 1000), f"r{number}"))

    def test_carries_eligible_time_and_skips_terminal_race(self):
        expected = random.Random(42).uniform(8, 12)
        with self.watch(1):
            self.assertAlmostEqual(self.scheduled.delay, expected)
            self.clock = 6
            self.finish(1, 4)
            self.fault.terminal_observed()
        self.clock = 100
        with self.watch(2):
            self.assertAlmostEqual(self.scheduled.delay, expected - 4)
            self.clock = 100 + expected - 4
            self.finish(2, self.clock + 0.001)
            self.clock += 0.001
            self.scheduled.callback(*self.scheduled.args)
        self.signal.assert_not_called()
        self.clock = 200
        with self.watch(3):
            self.assertEqual(self.scheduled.delay, 0)
            self.scheduled.callback(*self.scheduled.args)
        self.signal.assert_called_once_with(3, signal.SIGKILL)

    def test_restart_time_is_paused_and_next_draw_is_reproducible(self):
        draws = random.Random(42)
        first, second = draws.uniform(8, 12), draws.uniform(8, 12)
        self.assertEqual(self.fault.data["draws"], [first])
        self.clock = 100
        self.fault.data["hits"].append({})
        self.fault.restarted(self.process, "http://new")
        self.clock = 102
        with self.watch(1, accepted=100_000):
            self.assertAlmostEqual(self.scheduled.delay, second - 2)
        self.assertEqual(self.fault.data["draws"], [first, second])

    def test_signal_without_owned_dispatch_is_unexpected(self):
        with self.watch(1):
            self.process.returncode = -signal.SIGKILL
        with self.assertRaisesRegex(RuntimeError, "退出与本次随机中断记录不符"):
            self.fault.capture_exit(self.process, {"runId": "r1"}, Mock())
        self.assertEqual(self.fault.data["status"], "UNEXPECTED_EXIT")
        self.assertFalse(self.fault.data["hits"])

    def test_terminal_committed_by_exit_is_a_boundary_hit(self):
        with sqlite3.connect(self.db) as db:
            db.executescript("CREATE TABLE sandbox_registrations(container_name TEXT);"
                             "CREATE TABLE verifier_runs(id TEXT, status TEXT, copy_id TEXT, reply_limit INTEGER,"
                             "executor_run_id TEXT)")
        self.fault.generation_directory(False)
        with self.watch(1):
            self.clock += self.scheduled.delay
            self.scheduled.callback(*self.scheduled.args)
        self.finish(1, self.clock)
        self.process.returncode = -signal.SIGKILL
        with patch("random_restart.read_activity", return_value={"finished_at": self.fault.wall_clock()}):
            self.fault.capture_exit(self.process, {"runId": "r1"}, Mock())
        self.assertTrue(self.fault.data["hits"][0]["runBoundary"])


def smoke(case_file, output):
    output.mkdir(mode=0o700, parents=True)
    case = bench.read_case(case_file)
    case["sessions"] = case["sessions"][:1]
    case["gradeAfterRuns"] = []
    case["grader"] = fixture_grade(output, final_run=5)
    model = script()
    model["requests"]["mr-run-1-t3"] = model["requests"]["mr-run-1-t2"]
    model["requests"]["mr-run-1-t1"] = tool("shell", command=CHECK_VISIBLE + " && sleep 7")
    model["requests"]["mr-run-1-t2"] = tool("shell", command=CHECK_VISIBLE + " && sleep 7")
    bench.write_json(output / "model.json", model)
    profile = output / "service.json"
    bench.write_json(profile, {"stateDirectory": "unused", "model": {"type": "scripted", "scriptFile": "model.json"}})
    bench.build_service(offline=True)
    bench.write_json(output / "plan.json", {"trials": [{"id": name} for name in ("baseline", "faults", "startup-failure")]})
    for name in ("baseline", "faults", "startup-failure"):
        args = argparse.Namespace(service=profile, profile=name, parallel_cases=1, run_timeout=None,
                                  startup_timeout=45, grade_timeout=20, observe=0.1, allow_real_model=False,
                                  restart_at_r16=False)
        fault = partial(RandomRestart, interval=(2.0, 2.2), seed=42) if name != "baseline" else None
        address = bench.service_address

        def startup(process, log, seconds):
            if name == "startup-failure" and log.name == "service-restart.log":
                raise TimeoutError("固定演练模拟重启不能就绪")
            return address(process, log, seconds)

        with patch.object(bench, "service_address", side_effect=startup):
            result = bench.run_trial(args, case, output, trial_id=name, prepare_trace=install_capture,
                                     fault_factory=fault)
        archive = output / name
        report = bench.long_report.collect(archive)
        assert report == bench.read_json(archive / "long-report.json"), result
        hits = report["recovery"].get("hits", [])
        if name == "startup-failure":
            assert report["recovery"]["status"] == "ERROR", result
            assert len(hits) == 1 and hits[0]["progressStatus"] == "RESTART_NOT_READY", hits
            continue
        assert result["status"] == "PASSED" and not result["errors"], result
        assert len(result["runs"]) == len(result["messageReceipts"]) == 5, result
        with closing(bench.metrics.open_trace(archive / "trace.sqlite")) as db:
            accepted = list(db.execute("""
                SELECT m.client_request_id, r.id FROM executor_runs r
                JOIN session_input_messages m ON m.original_executor_run_id=r.id
                WHERE m.source='USER' ORDER BY r.accepted_order
            """))
        assert [tuple(row) for row in accepted] == [
            (receipt["requestId"], receipt["runId"]) for receipt in result["messageReceipts"]
        ], accepted
        if name == "baseline":
            assert report["recovery"]["status"] == "NOT_INJECTED" and not hits
            continue
        assert len(hits) >= 2 and all(hit["runId"] == "run-1" and hit["exitCode"] == -signal.SIGKILL
                                     for hit in hits[:2]), hits
        assert all(hit["runTerminal"]["outcome"] == "COMPLETED" and not hit["runBoundary"] for hit in hits[:2]), hits
        assert hits[0]["progressStatus"] == "NO_PROGRESS_BEFORE_NEXT_KILL", hits
        assert hits[-1]["progressStatus"] == "DURABLE_PROGRESS", hits
        for hit in hits:
            manifest = bench.read_json(archive / "manifest.json")
            old, new = manifest["serviceGenerations"][hit["generation"] - 1:hit["generation"] + 1]
            assert (old["pid"], new["pid"], old["exitCode"]) == (hit["pid"], hit["newPid"], -signal.SIGKILL), hit
        assert bench.file_digest(archive / "patch.diff") == bench.file_digest(output / "baseline/patch.diff")
    from benchmark_random_recovery import report
    rows = report(output)
    assert rows["baseline"]["interruptions"] == 0 and rows["faults"]["inFlightInterruptions"] >= 2
    assert rows["startup-failure"]["recoveryStatus"] == "ERROR"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--case", type=Path)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if bool(args.case) != bool(args.output):
        parser.error("--case 与 --output 需同时提供")
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(ScheduleTest)
    if not unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful():
        raise SystemExit(1)
    if args.case:
        smoke(args.case.resolve(strict=True), args.output.resolve())
