"""Negative evidence controls for E1's actual-input and grader checks."""
import copy
import unittest

from recall_probe import visible_receipt


class RecallReceiptTest(unittest.TestCase):
    def setUp(self):
        self.call = {"provider_call_id": "p1", "tool_name": "read_task_memory", "arguments": {"version": 2},
                     "status": "SUCCESS", "source": "HARNESS", "evidence": None, "output": "frozen body"}
        self.messages = [
            {"role": "ASSISTANT", "content": [{"type": "tool_call", "providerCallId": "p1", "name": "read_task_memory",
                                               "arguments": {"version": 2}}]},
            {"role": "USER", "content": [{"type": "tool_result", "providerCallId": "p1",
                                          "content": "状态: SUCCESS（来源: HARNESS）\nfrozen body"}]},
        ]

    def test_match_requires_provider_call_id_arguments_status_and_body(self):
        self.assertTrue(visible_receipt(self.messages, self.call))
        mutations = [(0, "arguments", {"version": 1}), (0, "name", "task_memory_search"),
                     (1, "providerCallId", "other"), (1, "content", self.call["output"]),
                     (1, "content", "状态: FAILURE（来源: HARNESS）\nfrozen body")]
        for index, key, value in mutations:
            with self.subTest(index=index, key=key):
                messages = copy.deepcopy(self.messages)
                messages[index]["content"][0][key] = value
                self.assertFalse(visible_receipt(messages, self.call))

    def test_old_pair_does_not_prove_a_new_read(self):
        messages = self.messages + [{"role": "ASSISTANT", "content": [{"type": "text", "text": "no read"}]}]
        self.assertFalse(visible_receipt(messages, self.call))


if __name__ == "__main__":
    unittest.main()
