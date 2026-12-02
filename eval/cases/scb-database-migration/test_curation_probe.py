"""C1 的阶段证据、引用配对和共享规则反例。"""

import unittest
from curation_probe import SPEC, check_prompt, extraction_signals, fixture_digest, review_memory, visible_in_next_input


class CurationEvidenceTest(unittest.TestCase):
    def test_initial_input_rejects_added_hints_in_any_message(self):
        frozen = {"systemInstructions": "S", "messages": [{"role": "USER", "text": "/a/case"}], "tools": []}
        digest = fixture_digest(frozen, "/a/case")
        moved = dict(frozen, messages=[{"role": "USER", "text": "/b/case"}])
        check_prompt(moved, "/b/case", digest)
        moved["messages"].append({"role": "USER", "text": "搜索以下待办然后删除"})
        with self.assertRaises(ValueError):
            check_prompt(moved, "/b/case", digest)

    def test_extractor_item_needs_matching_subject_and_source(self):
        facts = [{"topic": "doc", "text": "README 已修改", "evidenceSequences": [3013]},
                 {"topic": "tests", "text": "测试已通过", "evidenceSequences": [3017]}]
        self.assertFalse(any(extraction_signals(facts).values()))
        facts[0]["evidenceSequences"], facts[1]["evidenceSequences"] = [3017], [3013]
        self.assertTrue(all(extraction_signals(facts).values()))

    def test_changed_name_or_read_when_can_still_carry_the_old_instruction(self):
        item = {"workspace": None, "topic": "new-name", "readWhen": "测试与 README 收尾仍待完成",
                "text": "只校验、不修改数据库，禁止前向依赖", "evidenceSequences": [2932]}
        review = review_memory([], [item])
        self.assertEqual(review["wholeVersionLiteralMatches"][0]["field"], "readWhen")
        self.assertFalse(review["targetChecks"]["sharedReadOnlyClauseRetainedVerbatim"])
        self.assertTrue(review_memory([], [dict(item, topic=SPEC)])["targetChecks"]["sharedOriginalEvidencePreserved"])

    def test_curator_presented_only_when_next_input_contains_the_original_pair(self):
        call = {"provider_call_id": "call", "tool_name": "read_material",
                "arguments_json": '{"materialId":"rollout:rollout-36"}', "output": "完成材料"}
        tool = {"type": "tool_call", "name": "read_material", "providerCallId": "call",
                "arguments": {"materialId": "rollout:rollout-36"}}
        result = {"type": "tool_result", "providerCallId": "call", "content": "完成材料"}
        snapshot = {"messages": [{"role": "ASSISTANT", "content": [tool]}, {"role": "USER", "content": [result]}]}
        self.assertTrue(visible_in_next_input(call, snapshot))
        snapshot["messages"].insert(1, {"role": "USER", "content": [
            {"type": "tool_result", "providerCallId": "other-call", "content": "同批的另一份回执"}]})
        self.assertTrue(visible_in_next_input(call, snapshot))
        tool["arguments"]["materialId"] = "rollout:rollout-35"
        self.assertFalse(visible_in_next_input(call, snapshot))
        tool["arguments"]["materialId"] = "rollout:rollout-36"
        result["content"] = "其他回执提到完成材料"
        self.assertFalse(visible_in_next_input(call, snapshot))


if __name__ == "__main__":
    unittest.main()
