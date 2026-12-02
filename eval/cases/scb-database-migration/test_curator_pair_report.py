import json
import tempfile
import unittest
from pathlib import Path

import curator_pair_report as pair


def call(turn, name, args, result, status="SUCCESS"):
    return {"id": f"call-{turn}", "turn_no": turn, "tool_name": name, "provider_call_id": f"p{turn}",
            "arguments_json": json.dumps(args), "output": result, "status": status}


def presented(c):
    return {"messages": [{"role": "ASSISTANT", "content": [{"type": "tool_call", "name": c["tool_name"],
            "providerCallId": c["provider_call_id"], "arguments": json.loads(c["arguments_json"])}]},
            {"role": "USER", "content": [{"type": "tool_result", "providerCallId": c["provider_call_id"],
            "content": c["output"]}]}]}


class PairMetricsTest(unittest.TestCase):
    def test_read_requires_visible_original_result_and_scope(self):
        item = {"topic": "old", "workspace": None, "text": "actual body", "readWhen": "when"}
        observed = call(1, "read_task", {}, "#0 topic=old scope=shared\n  何时读取: when\n  actual body\n  证据: #1\n")
        hidden = call(2, "read_task_memory", {"topic": "old"}, observed["output"])
        known = [item, dict(item, workspace="/different")]
        metrics = pair.read_metrics([observed, hidden], {2: presented(observed)}, known)
        self.assertEqual(metrics["completeBaselineTopicsReadCount"], 1)
        self.assertEqual(metrics["receivedBaselineBodyChars"], len("actual body"))

    def test_partial_repair_counts_semantically_identical_reordered_edits(self):
        edit = {"kind": "remove", "scope": "shared", "topic": "todo"}
        old = call(1, "submit_task_memory", {"changes": [edit, {"kind": "update", "topic": "x"}]},
                   "too large", status="FAILURE")
        new = call(2, "submit_task_memory", {"changes": [dict(reversed(list(edit.items())))]}, "OK")
        summary = pair.read_metrics([old, new], {}, [])
        self.assertEqual(summary["submissions"][1]["unchangedFromRejectedSubmission"], 1)

    def test_missing_archive_cannot_supply_cost(self):
        with tempfile.TemporaryDirectory() as tmp:
            result = pair.trial(Path(tmp), 8, False)
            self.assertFalse(result["costComparable"])
            self.assertTrue(result["issues"])
            self.assertFalse((Path(tmp) / "state/jadecodeii.db").exists())


if __name__ == "__main__":
    unittest.main()
