import hashlib
import json
import sqlite3
import unittest
from unittest.mock import patch

import paired_curation as pair


class FrozenCuratorSettingsTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.executescript("""
            PRAGMA user_version=9;
            CREATE TABLE curator_runs(task_id,base_version,reply_limit,settings_snapshot);
            CREATE TABLE sessions(id,workspace_path);
            INSERT INTO sessions VALUES('session-5','/first/workspace');
        """)
        self.settings = {"attemptLimit": 3, "turnLimit": 30}
        self.db.execute("INSERT INTO curator_runs VALUES ('task-1',36,30,?)", (json.dumps(self.settings),))
        self.fixture = {"mode": "scripted", "serviceCommit": pair.CURATOR_30_COMMIT, "sqliteSchema": 9,
                        "curatorTurnLimit": 30, "derivation": [{"scope": "/first/workspace"}]}
        pin = hashlib.sha256(b'{"attemptLimit":3}').hexdigest()
        self.enterContext(patch.dict(pair.SETTINGS_PINS, scripted=pin))

    def audit(self):
        return pair.frozen_settings(self.db, self.fixture, "scripted")

    def test_twenty_turn_trace_cannot_impersonate_thirty(self):
        for column, value in [("reply_limit", 20), ("settings_snapshot", json.dumps(dict(self.settings, turnLimit=20)))]:
            with self.subTest(column=column):
                self.db.execute(f"UPDATE curator_runs SET {column}=?", (value,))
                with self.assertRaisesRegex(ValueError, "Frozen Curator reply limit"):
                    self.audit()
                self.db.execute("UPDATE curator_runs SET reply_limit=30,settings_snapshot=?", (json.dumps(self.settings),))
        self.assertEqual(self.audit()["curatorTurnLimit"], 30)

    def test_other_frozen_settings_must_match_original(self):
        self.db.execute("UPDATE curator_runs SET settings_snapshot=?", (json.dumps(dict(self.settings, attemptLimit=5)),))
        with self.assertRaisesRegex(ValueError, "settings differ"):
            self.audit()

    def test_sibling_trace_rejected_even_with_same_budget(self):
        self.db.execute("UPDATE sessions SET workspace_path='/second/workspace'")
        with self.assertRaisesRegex(ValueError, "different workspaces"):
            self.audit()

    def test_relabelled_fixture_rejected(self):
        self.fixture.pop("curatorTurnLimit")
        with self.assertRaisesRegex(ValueError, "fixture turn limit"):
            self.audit()


if __name__ == "__main__":
    unittest.main()
