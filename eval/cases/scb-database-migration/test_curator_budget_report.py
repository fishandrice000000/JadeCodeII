import json
import unittest

import curator_budget_report as report


class BudgetReportTest(unittest.TestCase):
    def test_private_cutoff_and_repeated_edits_keep_scope_evidence_and_success_order(self):
        item = {"workspace": None, "topic": "decision", "readWhen": "when", "text": "old", "evidenceSequences": [1]}
        neighbor = dict(item, workspace="/tmp/workspace")
        calls = []

        def edit(turn, revision, text, evidence, status="SUCCESS"):
            args = {"kind": "update", "topic": "decision", "scope": "shared", "readWhen": "when", "text": text,
                    "evidenceSequences": evidence, "sourceMaterials": ["rollout:rollout-36"]}
            calls.append({"turn_no": turn, "tool_name": "edit_task_memory", "status": status,
                          "arguments_json": json.dumps(args), "output": f"草稿已保存，draftRevision={revision}，shared"})

        edit(20, 1, "old directive", [2])
        edit(20, 2, "fixed", [4, 3, 3])
        edit(20, 3, "uncommitted", [8], "FAILURE")
        edit(21, 3, "old", [1])
        run = {"draft_revision": 3, "draft_edits": "[]"}
        cutoff, final = report.draft_checkpoints([item, neighbor], calls, run, 21)
        self.assertEqual(cutoff["draftRevision"], 2)
        self.assertEqual(cutoff["memory"], [dict(item, text="fixed", evidenceSequences=[3, 4]), neighbor])
        self.assertEqual(final["memory"], [item, neighbor])
        self.assertEqual(final["netEdits"], [])
        with self.assertRaisesRegex(ValueError, "修订号不连续"):
            report.draft_checkpoints([item, neighbor], [calls[1], calls[0], *calls[2:]], run, 21)

    def test_retry_and_partial_usage_stay_with_the_original_logical_turn(self):
        ok = {"turn_no": 20, "attempt_no": 1, "status": "OK", "provider": "opencode-go", "adopted": True,
              "input_tokens": 10, "output_tokens": 1, "cache_read_tokens": 20, "cache_write_tokens": 0}
        failed = dict(ok, turn_no=21, status="REQUEST_TIMEOUT", adopted=False, output_tokens=None)
        retry = dict(ok, turn_no=21, attempt_no=2)
        prefix = report.segment([ok, failed, retry], [], 1, 20, 5)
        suffix = report.segment([ok, failed, retry], [], 21, 30, 10)
        self.assertEqual((prefix["attemptedTurns"], prefix["knownTokens"], prefix["elapsedMs"]), (1, 31, 5))
        self.assertEqual((suffix["attemptedTurns"], suffix["knownTokens"], suffix["missingFinalUsageAttempts"]), (1, 61, 1))
        self.assertEqual((suffix["usage"]["attempts"], suffix["usage"]["retries"], suffix["usage"]["failed_attempts"]),
                         (2, 1, 1))


if __name__ == "__main__":
    unittest.main()
