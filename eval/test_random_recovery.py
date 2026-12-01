#!/usr/bin/env python3
"""用可控时钟及固定模型检查随机终止和恢复的评测链路。"""

import argparse
import random
import signal
import sqlite3
import time
import unittest
from contextlib import closing
from functools import partial
from pathlib import Path
from subprocess import Popen
from tempfile import TemporaryDirectory
from threading import Event, Thread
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

    def expire_while_locked(self, terminal):
        with self.watch(1):
            occupied = Event()
            read = self.fault.status_at_boundary

            def read_boundary():
                try:
                    return read()
                except sqlite3.OperationalError:
                    occupied.set()
                    raise

            self.clock += self.scheduled.delay
            with (closing(sqlite3.connect(self.db)) as writer,
                  patch.object(self.fault, "status_at_boundary", side_effect=read_boundary)):
                writer.execute("BEGIN EXCLUSIVE")
                timer = Thread(target=self.scheduled.callback, args=self.scheduled.args)
                timer.start()
                try:
                    self.assertTrue(occupied.wait(3), "到期检查应碰到实际 SQLite 排他锁")
                    self.signal.assert_not_called()
                    self.clock += 0.6
                    if terminal:
                        writer.execute("UPDATE executor_runs SET finished_at=? WHERE id='r1'",
                                       (self.fault.wall_clock(),))
                finally:
                    writer.commit()
                    timer.join(timeout=3)
                self.assertFalse(timer.is_alive())

    def test_defers_signal_until_exclusive_lock_releases(self):
        self.expire_while_locked(terminal=False)
        self.signal.assert_called_once_with(3, signal.SIGKILL)
        self.assertEqual(self.fault.pending["triggerDelayMs"], 600)
        self.assertGreaterEqual(self.fault.pending["busyRetries"], 1)

    def test_respects_terminal_committed_while_waiting_for_lock(self):
        self.expire_while_locked(terminal=True)
        self.signal.assert_not_called()
        self.assertEqual(self.fault.remaining, 0)


class ReportTest(unittest.TestCase):
    def test_first_attempt_can_precede_first_input_snapshot(self):
        finish = {"kind": "RUN_TERMINAL", "id": "run-1", "snapshotId": None, "atMs": 160, "outcome": "COMPLETED"}
        delivery = {"kind": "MODEL_ATTEMPT", "id": "a1", "snapshotId": None, "atMs": 122,
                    "detail": "DELIVERY", "outcome": None}
        executor = {"kind": "MODEL_ATTEMPT", "id": "a2", "snapshotId": "turn", "atMs": 155,
                    "detail": "EXECUTOR", "outcome": None}
        with TemporaryDirectory() as scratch:
            archive = Path(scratch)
            snapshot = archive / "before-restart.sqlite"
            snapshot.touch()
            data = {"hits": [{"runId": "run-1", "evidence": ".", "signalAtMs": 100,
                              "exitAtMs": 101, "readyAtMs": 128}]}
            with patch.object(bench.long_report, "run_events", side_effect=([delivery, executor, finish], [])):
                hit, = bench.long_report.random_recovery(archive, data, snapshot)["hits"]
        self.assertEqual(hit["firstModelAttempt"], delivery)
        self.assertEqual(hit["firstInputSnapshot"], executor)


HOT_JOURNAL = bytes.fromhex("d9d505f920a163d7")
PROBE_ROWS = 4500


def prepare_hot_transaction(database):
    install_capture(database)
    with closing(sqlite3.connect(database)) as db:
        db.executescript(f"""
            CREATE TABLE journal_probe(id INTEGER PRIMARY KEY, payload BLOB NOT NULL);
            WITH RECURSIVE pages(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM pages WHERE n<{PROBE_ROWS})
            INSERT INTO journal_probe SELECT n, CAST('J' || zeroblob(4095) AS BLOB) FROM pages;
            CREATE TRIGGER journal_probe_on_result AFTER INSERT ON agent_tool_results
            WHEN NEW.tool_call_id='call-run-1-t1-b0' AND NEW.source='WORKER'
            BEGIN
                UPDATE journal_probe SET payload=zeroblob(4096);
                SELECT sum(n) FROM (
                    WITH RECURSIVE hold(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM hold WHERE n<20000000)
                    SELECT n FROM hold
                );
            END;
        """)


def hot_journal_smoke(case, output, args):
    args.profile = "hot-journal"
    live_journal = None
    saw_spill = False
    read_boundary = RandomRestart.status_at_boundary

    def prepare(database):
        nonlocal live_journal
        live_journal = database.with_name(database.name + "-journal")
        prepare_hot_transaction(database)

    def boundary_after_spill(fault):
        nonlocal saw_spill
        boundary = read_boundary(fault)
        if saw_spill or boundary != (None,):
            return boundary
        # 将测试中的边界检查和实际发信号之间拉开，确保命中真实服务的未提交事务。
        limit = time.monotonic() + 15
        while time.monotonic() < limit:
            try:
                with live_journal.open("rb") as log:
                    if log.read(len(HOT_JOURNAL)) == HOT_JOURNAL:
                        saw_spill = True
                        return boundary
            except FileNotFoundError:
                pass
            time.sleep(0.01)
        raise RuntimeError("实际服务的写事务未产生热回滚日志")

    with patch.object(RandomRestart, "status_at_boundary", boundary_after_spill):
        result = bench.run_trial(args, case, output, trial_id=args.profile, prepare_trace=prepare,
                                 fault_factory=partial(RandomRestart, interval=(1.8, 2.0), seed=42))
    assert result["status"] == "PASSED" and not result["errors"], result["errors"]
    assert saw_spill
    archive = output / args.profile
    hit = bench.long_report.collect(archive)["recovery"]["hits"][0]
    evidence = archive / hit["evidence"]
    journal = evidence / "before-restart.raw/jadecodeii.db-journal"
    with journal.open("rb") as log:
        assert log.read(len(HOT_JOURNAL)) == HOT_JOURNAL
    assert hit["runId"] == "run-1" and hit["before"]["status"] == "RUNNING", hit
    assert hit["runTerminal"]["outcome"] == "COMPLETED", hit
    assert hit["progressStatus"] == "DURABLE_PROGRESS" and hit["newPid"] != hit["pid"], hit
    for trace in (evidence / "before-restart.sqlite", archive / "trace.sqlite"):
        with closing(bench.metrics.open_trace(trace)) as db:
            assert db.execute("PRAGMA integrity_check").fetchone()[0] == "ok"
            assert db.execute("""
                SELECT count(*) FROM journal_probe WHERE substr(payload,1,1)=x'4a'
            """).fetchone()[0] == PROBE_ROWS
    assert bench.file_digest(archive / "patch.diff") == bench.file_digest(output / "baseline/patch.diff")
    bench.write_json(archive / "hot-journal-check.json", {
        "runId": hit["runId"], "journalBytes": journal.stat().st_size,
        "runStatusAtExit": hit["before"]["status"], "runTerminal": hit["runTerminal"],
        "firstProgress": hit["firstProgress"], "intactProbeRows": PROBE_ROWS,
        "oldPid": hit["pid"], "newPid": hit["newPid"],
    })


def smoke(case_file, output):
    output.mkdir(mode=0o700, parents=True)
    case = bench.read_case(case_file)
    case["sessions"] = case["sessions"][:1]
    case["goalRuns"] = [5]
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
    names = ("baseline", "faults", "startup-failure")
    bench.write_json(output / "plan.json", {"trials": [{"id": name} for name in (*names, "hot-journal")]})
    for name in names:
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
    # 热日志这场只让第一个 shell 慢执行，恢复后的下一个模型回复直接完成 R1。
    del model["requests"]["mr-run-1-t3"]
    model["requests"]["mr-run-1-t2"] = script()["requests"]["mr-run-1-t2"]
    bench.write_json(output / "hot-model.json", model)
    hot_profile = bench.read_json(profile)
    hot_profile["model"]["scriptFile"] = "hot-model.json"
    args.service = output / "hot-service.json"
    bench.write_json(args.service, hot_profile)
    hot_journal_smoke(case, output, args)
    from benchmark_random_recovery import report
    rows = report(output)
    assert rows["baseline"]["interruptions"] == 0 and rows["faults"]["inFlightInterruptions"] >= 2
    assert rows["startup-failure"]["recoveryStatus"] == "ERROR"
    assert rows["hot-journal"]["status"] == "PASSED"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--case", type=Path)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if bool(args.case) != bool(args.output):
        parser.error("--case 与 --output 需同时提供")
    suite = unittest.defaultTestLoader.loadTestsFromModule(__import__(__name__))
    if not unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful():
        raise SystemExit(1)
    if args.case:
        smoke(args.case.resolve(strict=True), args.output.resolve())
