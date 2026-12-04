"""验收复核的归因、未交付口径和预算审计的反例。"""
import sqlite3
import unittest

from delivery import budget_receipt
from fixed import classify
from scoring import transitions


class QualityTest(unittest.TestCase):
    def test_paired_changes(self):
        before = {"fixed": False, "broken": True, "same": True}
        after = {"broken": False, "fixed": True, "same": True}
        self.assertEqual(transitions(before, after),
                         {"N": 3, "initialPassed": 2, "F": 1, "B": 1, "U": 0, "undelivered": 0})

    def test_undelivered_keeps_every_check(self):
        self.assertEqual(transitions({"x": False, "y": True}, None),
                         {"N": 2, "initialPassed": 1, "F": 0, "B": 0, "U": 1, "undelivered": 1})

    def test_grades_must_cover_identical_boolean_checks(self):
        for other in ({"z": True}, {"x": 1}, {}):
            with self.subTest(other=other), self.assertRaises(ValueError):
                transitions({"x": True}, other)

    def test_report_must_match_cited_observation(self):
        report = {"passed": False, "summary": "移除 BOM", "evidence": ["打开文件时看到 BOM"]}
        decision = {"status": "cited", "blocking": True, "quote": "移除 BOM", "toolCalls": ["read"]}
        self.assertEqual(classify(decision, report, {"read"}), ("cited", True, True))
        self.assertEqual(classify({**decision, "toolCalls": []}, report, {}), ("cited", True, False))
        for change in ({"toolCalls": ["another-run"]}, {"quote": "未运行的实验"}, {"status": "ambiguous"}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                classify({**decision, **change}, report, {"read"})
        with self.assertRaises(ValueError):
            classify(decision, {**report, "passed": True}, {"read"})

    def test_budget_charges_unfinished_attempt_and_excludes_unsent(self):
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.row_factory = sqlite3.Row
        db.executescript("""
            CREATE TABLE quality_sends(attempt_id,attempt,state,reserved,charged);
            CREATE TABLE model_attempts(attempt_id,purpose,started_at);
            CREATE TABLE model_attempt_usage(attempt_id,input_tokens,cache_read_tokens,cache_write_tokens,output_tokens);
            INSERT INTO quality_sends VALUES ('one',1,'MEASURED',100,18),('two',2,'SENT',100,0),
                ('three',1,'COST_LIMIT',100,0),('four',1,'AFTER_END',100,0);
            INSERT INTO model_attempts VALUES ('one','ROLLOUT',1),('two','ROLLOUT',2),('three','VERIFIER',3),
                ('four','CURATOR',4);
            INSERT INTO model_attempt_usage VALUES ('one',2,1,2,2);
            """)
        result = budget_receipt(db, (1, 2, 3, 4))
        self.assertEqual((result["attempts"], result["retries"], result["charged"], result["missingUsage"]),
                         (2, 1, 118, 1))
        self.assertEqual(result["denied"], ["COST_LIMIT"])
        with self.assertRaises(ValueError):
            budget_receipt(db, (1, 1, 1, 1))


if __name__ == "__main__":
    unittest.main()
