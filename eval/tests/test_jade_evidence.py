"""现行 Jade 单次发布观察与退出快照。"""
import shutil
import sqlite3
import tempfile
import unittest
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

from eval.agents.jade import metrics, service


class JadeEvidenceTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.db = self.root / "source.db"
        self.trace = self.root / "trace.sqlite"
        with closing(sqlite3.connect(self.db)) as db:
            db.execute("CREATE TABLE task_rollout_requests(session_id, after_evidence_sequence, "
                       "through_evidence_sequence, completed_version)")
            db.execute("INSERT INTO task_rollout_requests VALUES ('s', 0, 4, 2)")
            db.commit()

    def test_publication_keeps_one_coverage_record_only_when_evidence_exists(self):
        run = {"sessionId": "s", "runId": "r"}
        for target, status in [(None, "NO_EVIDENCE"), (4, "COVERED"), (5, "UNOBSERVED")]:
            with self.subTest(target=target), patch.object(metrics, "evidence_end", return_value=target):
                result = service.observe_publication(self.db, run, 0)
                self.assertEqual(result["status"], status)
                self.assertEqual(result["coverage"], [] if target is None else [
                    {"sessionId": "s", "targetEvidence": target, "coveredThrough": 4,
                     "publishedVersions": [2], "coveredTarget": target == 4}])

    def test_plain_snapshot_needs_no_raw_copy(self):
        metrics.snapshot_after_exit(self.db, self.trace)
        self.assertFalse(self.trace.with_suffix(".raw").exists())
        with closing(metrics.open_trace(self.trace)) as db:
            self.assertTrue(metrics.task_coverage(db, "s", 4)["coveredTarget"])

    def test_wal_recovery_preserves_original_files(self):
        # 在最后一条连接关闭并自动回写前，复制一组静止的 WAL 文件。
        copied = self.root / "copy"
        copied.mkdir()
        with closing(sqlite3.connect(self.db)) as db:
            db.execute("PRAGMA journal_mode=WAL")
            db.execute("INSERT INTO task_rollout_requests VALUES ('s', 4, 8, 3)")
            db.commit()
            for path in self.root.glob("source.db*"):
                shutil.copyfile(path, copied / path.name)
        original = {p.name: p.read_bytes() for p in copied.iterdir()}
        self.assertIn("source.db-wal", original)
        metrics.snapshot_after_exit(copied / self.db.name, self.trace)
        for directory in (copied, self.trace.with_suffix(".raw")):
            self.assertEqual({p.name: p.read_bytes() for p in directory.iterdir()}, original)
        with closing(metrics.open_trace(self.trace)) as db:
            self.assertEqual(metrics.task_coverage(db, "s", 8)["publishedVersions"], [2, 3])
