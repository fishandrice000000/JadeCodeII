import json
import sqlite3
import tempfile
import unittest
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

from eval.engine.files import EVAL, ROOT, driver_digest, file_digest
from eval.experiments import compaction


class CompactionCaptureTest(unittest.TestCase):
    def setUp(self):
        self.trace = Path(self.enterContext(tempfile.TemporaryDirectory())) / "trace.sqlite"
        with closing(sqlite3.connect(self.trace)) as db:
            db.executescript((ROOT / "src/main/resources/sqlite-schema.sql").read_text(encoding="utf-8"))

    def add_run(self, db):
        db.execute("INSERT INTO tasks VALUES ('task', 1, 1)")
        db.execute("INSERT INTO task_versions VALUES ('task', 1, 1, 'goal', '[]', '[]', '[]', '', '[]', 1, 1, 1)")
        db.execute("INSERT INTO sessions(id, workspace_path, task_id) VALUES ('session', '/workspace', 'task')")
        db.execute("""
            INSERT INTO executor_runs(id, session_id, run_no, accepted_order, status, phase, reply_limit,
                                      authorization_mode, accepted_at, started_at)
            VALUES ('run', 'session', 1, 1, 'RUNNING', 'WORK', 10, 'NORMAL', 1, 2)
        """)

    def add_turn(self, db, number, text, *, source="HARNESS", attempted=True):
        turn = f"turn-{number}"
        messages = [{"role": "USER", "source": source, "content": [{"type": "text", "text": text}]}]
        db.execute("""
            INSERT INTO executor_turns(id, executor_run_id, turn_no, input_snapshot, attempt_count, created_at)
            VALUES (?, 'run', ?, ?, ?, ?)
        """, (turn, number, json.dumps({"messages": messages}), int(attempted), number * 10))
        if attempted:
            db.execute("""
                INSERT INTO model_attempts(attempt_id, request_id, attempt_no, purpose, executor_turn_id,
                                           provider, model, started_at)
                VALUES (?, ?, 1, 'EXECUTOR', ?, 'scripted', 'scripted', ?)
            """, (f"attempt-{turn}", turn, turn, number * 10 + 1))

    def test_capture_matches_publication_and_first_model_input(self):
        compaction.install_capture(self.trace)
        with closing(sqlite3.connect(self.trace)) as db, db:
            db.execute("PRAGMA foreign_keys = ON")
            self.add_run(db)
            appendix = {"readFiles": ["src/a.py"], "writtenFiles": ["src/b.py"]}
            summary = ("上下文摘要:\n保留断言\n\n<read-files>\nsrc/a.py\n</read-files>"
                       "\n\n<modified-files>\nsrc/b.py\n</modified-files>")
            self.add_turn(db, 1, "题面")
            self.add_turn(db, 2, "旧历史")
            db.execute("""
                INSERT INTO model_attempts(attempt_id, request_id, attempt_no, purpose, executor_turn_id,
                                           executor_run_id, provider, model, started_at)
                VALUES ('attempt-compact', 'compact', 1, 'COMPACTION', 'turn-1', 'run', 'scripted', 'scripted', 22)
            """)
            db.execute("""
                INSERT INTO context_compaction_summaries(session_id, covered_through_executor_turn_id,
                                                          summary_text, appendix_json)
                VALUES ('session', 'turn-1', '保留断言', ?)
            """, (json.dumps(appendix),))
            self.add_turn(db, 3, summary.replace("src/b.py", "src/old.py"))
            self.add_turn(db, 4, summary, source="USER")
            self.add_turn(db, 5, summary, attempted=False)
            self.add_turn(db, 6, summary)

        before = file_digest(self.trace)
        detail = compaction.collect(self.trace)
        self.assertTrue(detail["captureInstalled"])
        publication, = detail["runs"][0]["executor"]["publications"]
        self.assertEqual(publication["coveredThroughTurnId"], "turn-1")
        self.assertEqual(publication["afterTurnNumber"], 2)
        self.assertEqual(publication["text"], "保留断言")
        self.assertEqual(publication["appendix"], appendix)
        self.assertEqual(publication["firstPreparedRequest"]["requestId"], "turn-5")
        self.assertEqual(publication["firstRequest"]["requestId"], "turn-6")
        self.assertEqual(file_digest(self.trace), before)

    def test_earlier_endpoint_and_later_use_belong_to_triggering_run(self):
        compaction.install_capture(self.trace)
        with closing(sqlite3.connect(self.trace)) as db, db:
            db.execute("PRAGMA foreign_keys=ON")
            self.add_run(db)
            self.add_turn(db, 1, "上下文摘要:\n相同正文")
            for number in (2, 3):
                db.execute("UPDATE executor_runs SET status='COMPLETED', finished_at=3")
                db.execute("""
                    INSERT INTO executor_runs(id, session_id, run_no, accepted_order, status, phase, reply_limit,
                                              authorization_mode, accepted_at, started_at)
                    VALUES (?, 'session', ?, ?, 'RUNNING', 'WORK', 10, 'NORMAL', 1, 2)
                """, (f"run-{number}", number, number))
            db.execute("""
                INSERT INTO model_attempts(attempt_id,request_id,attempt_no,purpose,executor_turn_id,
                                           executor_run_id,provider,model,started_at)
                VALUES ('a','c',1,'COMPACTION','turn-1','run-2','scripted','scripted',23)
            """)
            db.execute("""
                INSERT INTO context_compaction_summaries(session_id,covered_through_executor_turn_id,
                                                          summary_text,appendix_json)
                VALUES ('session','turn-1','相同正文','{"readFiles":[],"writtenFiles":[]}')
            """)
            self.add_turn(db, 2, "上下文摘要:\n相同正文")
            db.execute("UPDATE executor_turns SET executor_run_id='run-3', turn_no=1 WHERE id='turn-2'")
        early, trigger, later = compaction.collect(self.trace)["runs"]
        self.assertFalse(early["executor"]["generations"])
        self.assertFalse(later["executor"]["publications"])
        self.assertEqual(trigger["executor"]["generations"][0]["candidateEnd"]["runId"], "run")
        publication, = trigger["executor"]["publications"]
        self.assertEqual(publication["afterTurnNumber"], 0)
        self.assertEqual(publication["firstRequest"]["runId"], "run-3")

    def test_default_schema_has_no_capture_and_started_trial_is_rejected(self):
        with closing(sqlite3.connect(self.trace)) as db, db:
            self.add_run(db)
        before = file_digest(self.trace)
        with self.assertRaisesRegex(ValueError, "尚未受理 Run"):
            compaction.install_capture(self.trace)
        with closing(sqlite3.connect(self.trace)) as db:
            objects = db.execute("SELECT name FROM sqlite_schema WHERE name GLOB 'benchmark_compaction_*'").fetchall()
        self.assertEqual(objects, [])
        self.assertFalse(compaction.collect(self.trace)["captureInstalled"])
        self.assertEqual(file_digest(self.trace), before)

    def test_standard_driver_digest_excludes_specialized_capture(self):
        capture_path = EVAL / "experiments/compaction.py"
        metrics_path = EVAL / "agents/jade/metrics.py"
        baseline = driver_digest()
        with patch("eval.engine.files.file_digest",
                   side_effect=lambda path: "changed" if path == capture_path else file_digest(path)):
            self.assertEqual(driver_digest(), baseline)
        with patch("eval.engine.files.file_digest",
                   side_effect=lambda path: "changed" if path == metrics_path else file_digest(path)):
            self.assertNotEqual(driver_digest(), baseline)
