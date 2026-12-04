"""离线核对故障登记、进程回执和固定回复的输入门槛。"""

import json
import sqlite3
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

import benchmark as bench
from benchmark_scripted_recovery import (
    DECISION, DECISION_FILE, GATE_VALUES, check_input, install_input_checks, old_containers_at_run_end,
    write_in_patch,
)
from recovery_schedule import Crash, ScheduledRestart


class ScriptedRecoveryTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.db = self.root / "state.db"
        with sqlite3.connect(self.db) as db:
            db.executescript("""
                CREATE TABLE executor_turns (id TEXT PRIMARY KEY, executor_run_id TEXT, turn_no INT,
                                            input_snapshot TEXT);
                CREATE TABLE model_attempts (executor_turn_id TEXT);
                CREATE TABLE model_replies (id TEXT, executor_turn_id TEXT);
                CREATE TABLE agent_tool_calls (id TEXT, model_reply_id TEXT, tool_name TEXT,
                                               provider_call_id TEXT, arguments_json TEXT);
                CREATE TABLE agent_tool_results (tool_call_id TEXT, status TEXT, source TEXT, output TEXT);
            """)

    def schedule(self, *crashes):
        return ScheduledRestart(self.root / "fault", self.root, self.db, crashes)

    def test_can_prearm_second_crash_on_same_run(self):
        first = Crash(5, "AFTER_FILE_WRITE_BEFORE_RESULT_COMMIT", "call-5")
        second = Crash(5, "BEFORE_RECOVERED_TOOL_RESULT_COMMIT", "call-5", during_restart=True)
        fault = self.schedule(first, second)
        directory = fault.generation_directory(False)
        fault.arm(4)
        self.assertFalse((directory / "armed").exists())
        fault.arm(5)
        receipt = {"runNumber": 5, "runId": "run-5"}
        save = lambda path: path.write_text("patch", encoding="utf-8")
        for pid, crash in ((101, first), (102, second)):
            self.assertEqual((directory / "armed").read_text().splitlines(), [crash.point, "call-5"])
            (directory / "hit").write_text(f"{crash.point}\ncall-5\n{pid}\n")
            fault.capture_exit(SimpleNamespace(pid=pid, returncode=86), receipt, save)
            directory = fault.generation_directory(True)
        fault.restarted(SimpleNamespace(pid=103), "http://127.0.0.1:1")
        fault.finished(5)
        self.assertEqual(fault.data["restarts"], 2)
        self.assertEqual(fault.data["status"], "RESUMED")
        self.assertEqual([hit["pid"] for hit in fault.data["hits"]], [101, 102])
        for number in (1, 2):
            self.assertTrue((self.root / "recovery" / f"generation-{number}" / "before-restart.sqlite").is_file())

    def test_does_not_adopt_another_tools_exit(self):
        fault = self.schedule(Crash(5, "AFTER_FILE_WRITE_BEFORE_RESULT_COMMIT", "correct-call"))
        directory = fault.generation_directory(False)
        fault.arm(5)
        (directory / "hit").write_text("AFTER_FILE_WRITE_BEFORE_RESULT_COMMIT\nother-call\n101\n")
        with self.assertRaisesRegex(RuntimeError, "退出与登记不符"):
            fault.capture_exit(SimpleNamespace(pid=101, returncode=86), {"runNumber": 5, "runId": "run-5"},
                               self.fail)
        self.assertEqual(fault.data["status"], "UNEXPECTED_EXIT")
        self.assertFalse(fault.data["hits"])

    def test_check_fails_at_end_of_run_if_crash_did_not_hit(self):
        fault = self.schedule(Crash(5, "AFTER_FILE_WRITE_BEFORE_RESULT_COMMIT", "call-5"))
        fault.generation_directory(False)
        fault.arm(5)
        with self.assertRaisesRegex(RuntimeError, "未命中"):
            fault.finished(5)
        self.assertEqual(fault.data["status"], "NOT_HIT")

    def test_rejects_filename_in_summary_prose_and_preserves_input(self):
        install_input_checks(self.db)
        with sqlite3.connect(self.db) as db:
            body, appendix, *_ = GATE_VALUES
            message = {"role": "USER", "source": "HARNESS",
                       "content": [{"type": "text", "text": body + "\n说明里提到 delivery-11.txt"}]}
            goal = {"role": "USER", "source": "USER", "content": [{"type": "text", "text": "本次目标"}]}
            snapshot = {"messages": [goal, message]}
            db.execute("INSERT INTO executor_turns VALUES ('mr-run-11-t3','run-11',3,?)", (json.dumps(snapshot),))
            with self.assertRaisesRegex(sqlite3.IntegrityError, "缺少预期证据"):
                db.execute("INSERT INTO model_attempts VALUES ('mr-run-11-t3')")
        with self.assertRaises(bench.TrialCheckFailed):
            check_input(self.db, self.root, "run-11")
        failure, = bench.read_json(self.root / "input-failure.json")
        self.assertEqual(failure["inputSnapshot"], snapshot)
        self.assertEqual(failure["turnId"], "mr-run-11-t3")
        with sqlite3.connect(self.db) as db:
            message["content"][0]["text"] = body + appendix
            db.execute("UPDATE executor_turns SET input_snapshot = ?", (json.dumps(snapshot),))
            db.execute("INSERT INTO model_attempts VALUES ('mr-run-11-t3')")

    def test_requires_successful_receipt_from_the_original_file_read(self):
        install_input_checks(self.db)
        content = f"行号范围：1–1，起始行内偏移 0。\n{DECISION}\n"
        call = {"type": "tool_call", "name": "read_file", "providerCallId": "call-read_file",
                "arguments": {"path": DECISION_FILE}}
        receipt = {"type": "tool_result", "providerCallId": "call-read_file"}
        snapshot = {"messages": [{"role": "ASSISTANT", "content": [call]}, {"role": "USER", "content": [receipt]}]}
        with sqlite3.connect(self.db) as db:
            db.execute("INSERT INTO executor_turns VALUES ('mr-run-20-t1','run-20',1,'{}')")
            db.execute("INSERT INTO model_replies VALUES ('reply-20','mr-run-20-t1')")
            db.execute("INSERT INTO agent_tool_calls VALUES ('call-20','reply-20','read_file','call-read_file',?)",
                       (json.dumps(call["arguments"]),))
            db.execute("INSERT INTO agent_tool_results VALUES ('call-20','SUCCESS','WORKER',?)", (content,))
            db.execute("INSERT INTO executor_turns VALUES ('mr-run-20-t2','run-20',2,'{}')")
            start_attempt = "INSERT INTO model_attempts VALUES ('mr-run-20-t2')"
            for status, path, rendered_status, rendered_output in (
                ("FAILURE", DECISION_FILE, "FAILURE", content),
                ("SUCCESS", DECISION_FILE, "FAILURE", content),
                ("SUCCESS", "delivery-16.txt", "SUCCESS", content),
                ("SUCCESS", DECISION_FILE, "SUCCESS", content + "不属于原回执\n"),
            ):
                with self.subTest(status=status, path=path, rendered_status=rendered_status,
                                  rendered_output=rendered_output):
                    db.execute("UPDATE agent_tool_results SET status = ?", (status,))
                    db.execute("UPDATE agent_tool_calls SET arguments_json = ?", (json.dumps({"path": path}),))
                    receipt["content"] = f"状态: {rendered_status}（来源: WORKER）\n{rendered_output}"
                    db.execute("UPDATE executor_turns SET input_snapshot = ? WHERE turn_no = 2",
                               (json.dumps(snapshot),))
                    with self.assertRaisesRegex(sqlite3.IntegrityError, "缺少预期证据"):
                        db.execute(start_attempt)
            receipt["content"] = GATE_VALUES[-1] + content
            db.execute("UPDATE executor_turns SET input_snapshot = ? WHERE turn_no = 2", (json.dumps(snapshot),))
            db.execute(start_attempt)

    def test_r5_patch_must_prove_the_written_file_and_content(self):
        path = self.root / "workspace.diff"
        header = ("diff --git a/delivery-5.txt b/delivery-5.txt\n"
                  "new file mode 100644\nindex 0000000..73e9559\n"
                  "--- /dev/null\n+++ b/delivery-5.txt\n@@ -0,0 +1 @@\n")
        for patch, expected in (("", False), (header + "+wrong\n", False), (header + "+R5\n", True)):
            path.write_text(patch)
            self.assertEqual(write_in_patch(path), expected)

    def test_verifier_requires_containers_sampled_at_the_original_run_end(self):
        resources = self.root / "resources.jsonl"
        hit = {"runId": "run-16", "terminalObservedAtMs": 20}
        original = {"atMs": 21, "runId": "run-16", "event": "RUN_TERMINAL", "containers": {"old": "running"}}
        later = {"atMs": 23, "runId": "run-17", "event": "RUN_TERMINAL", "containers": {"old": "absent"}}
        registrations = [{"container_name": "old"}]
        resources.write_text(json.dumps(later) + "\n")
        self.assertEqual(old_containers_at_run_end(self.root, hit, registrations), {"old": None})
        resources.write_text(json.dumps(original) + "\n" + json.dumps(later) + "\n")
        self.assertEqual(old_containers_at_run_end(self.root, hit, registrations), {"old": "running"})


if __name__ == "__main__":
    unittest.main()
