"""分叉声明、现场身份及实际输入复核。"""
import copy
import json
import tempfile
import unittest
from pathlib import Path

from eval.engine.files import write_json
from eval.fork import observations, plan
from eval.fork.report import _identities, _pairs, _policy, _restore, _starting_inputs


class PlanTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = Path(temp.name) / "experiment.json"
        self.base = {"id": "experiment", "checkpoint": ".", "repeat": 2, "branches": [{"id": "a"}, {"id": "b"}]}

    def test_repeat_and_order(self):
        write_json(self.path, self.base)
        actual = [(i, b["id"]) for i, b in plan.schedule(plan.load(self.path))]
        self.assertEqual(actual, [(1, "a"), (1, "b"), (2, "b"), (2, "a")])

    def test_conflicts_and_untrusted_input(self):
        for extra in ({"id": "a"}, {"id": "../a"}, {"settings": {"execution.executorReplyLimit": True}},
                      {"settings": {"model.apiKey": 1}}, {"components": {"contextCompactor": "eval.Class"}},
                      {"settings": {"execution.retainedCompleteTurns": 2},
                       "components": {"contextCompactor": "retain-none"}},
                      {"settings": {"execution.compactionThresholdPercent": 75, "execution.compactionThresholdTokens": 1}},
                      {"interventions": {"taskMemory": {"visibility": "HIDDEN", "version": "V2"}}},
                      {"settings": {"execution": {"executorReplyLimit": 1}}}, {"options": {}}):
            with self.subTest(extra=extra), self.assertRaises(ValueError):
                experiment = copy.deepcopy(self.base)
                experiment["branches"][1].update(extra)
                write_json(self.path, experiment)
                plan.load(self.path)
        self.path.write_text('{"id":"a","id":"b"}')
        with self.assertRaisesRegex(ValueError, "重复"):
            plan.load(self.path)

    def test_setting_deltas_must_match_exactly(self):
        branch = {"settings": {"execution.executorReplyLimit": 1}}
        before = {"stateDirectory": "prefix", "execution": {"executorReplyLimit": 8}}
        after = {"stateDirectory": "trial", "execution": {"executorReplyLimit": 1}}
        self.assertEqual(plan.verify_settings(branch, before, after),
                         {"execution.executorReplyLimit": {"before": 8, "after": 1}})
        with self.assertRaises(ValueError):
            plan.verify_settings(branch, before, before)
        with self.assertRaises(ValueError):
            plan.verify_settings(branch, before, {**after, "workspaces": {"a": 1}})


class EvidenceTests(unittest.TestCase):
    def test_pair_eligibility_uses_the_same_repetition(self):
        rows = [{"round": i, "branchId": branch, "validity": state}
                for i, states in enumerate((("VALID", "VALID", "INVALID"),
                                            ("VALID", "UNCONFIRMED", "VALID")), 1)
                for branch, state in zip(("a", "b", "c"), states)]
        pairs = _pairs([{"id": b} for b in ("a", "b", "c")], rows)
        self.assertEqual([p["validRounds"] for p in pairs], [[1], [2], []])

    def test_hidden_scope_directory_and_version(self):
        row = {"task_id": "t", "version": 2, "content_version": 2, "goal": "目标", "constraints": '["约束"]',
               "memory": json.dumps([{"topic": "a", "readWhen": "公开", "workspace": None},
                                     {"topic": "b", "readWhen": "私有", "workspace": "/x"},
                                     {"topic": "c", "readWhen": "其他", "workspace": "/y"}])}
        msg = {"role": "USER", "source": "HARNESS", "taskInjection": {"taskId": "t", "version": 2},
               "content": [{"type": "text", "text": observations._directory(row, "/x", False)}]}
        snapshot = {"messages": [msg], "taskDirectoryIndex": 0}
        self.assertNotIn("其他", msg["content"][0]["text"])
        self.assertEqual(observations._input(snapshot, {2: row}, "/x", False, 2), 2)
        for hidden, ceiling in ((False, 1), (True, 2)):
            with self.assertRaises(ValueError):
                observations._input(snapshot, {2: row}, "/x", hidden, ceiling)
        msg["content"][0]["text"] = observations._directory(row, "/x", True)
        self.assertIn("目标", msg["content"][0]["text"])
        self.assertIn("约束", msg["content"][0]["text"])
        self.assertEqual(observations._input(snapshot, {2: row}, "/x", True, 2), 2)
        snapshot["messages"].append(msg)
        with self.assertRaises(ValueError):
            observations._input(snapshot, {2: row}, "/x", True, 2)
        snapshot["messages"][-1] = {key: value for key, value in msg.items() if key != "taskInjection"}
        with self.assertRaises(ValueError):
            observations._input(snapshot, {2: row}, "/x", True, 2)

    def test_every_outbound_attempt_has_its_own_trial_scope(self):
        purposes = ("EXECUTOR", "VERIFIER", "ROLLOUT", "CURATOR", "COMPACTION")
        attempts, outbound = [], []
        for i, purpose in enumerate(purposes):
            scope = "jadecodeii-branch-" + purpose.lower() + "-session"
            attempts.append({"request_id": str(i), "purpose": purpose, "attempt_no": 1, "provider": "opencode-go"})
            outbound.append({"requestId": str(i), "purpose": purpose, "attempt": 1, "provider": "opencode-go",
                             "outboundScope": scope, "providerSessionId": scope})
        policy = {"outboundNamespace": "branch", "outbound": outbound}
        observations._outbound(attempts, policy)
        with self.assertRaisesRegex(ValueError, "新增模型尝试"):
            observations._outbound(attempts[:-1], policy)
        outbound[-1]["providerSessionId"] = "prefix"
        with self.assertRaisesRegex(ValueError, "供应商会话"):
            observations._outbound(attempts, policy)

    def test_first_request_divergence_excludes_group(self):
        trials = [{"validity": "VALID", "conditionSha256": key,
                   "firstInput": {"contextSha256": key, "instructionsAndToolsSha256": "same", "fullSha256": key},
                   "runs": [{"executor": {"generations": []}}], "settingsDiff": {}} for key in ("one", "two")]
        _starting_inputs(trials)
        self.assertEqual(["INVALID", "INVALID"], [t["validity"] for t in trials])

    def test_policy_does_not_follow_an_arbitrary_version(self):
        with tempfile.TemporaryDirectory() as tmp:
            branch = {"id": "a", "interventions": {"taskMemory": {"visibility": "HIDDEN", "version": "FIXED"}}}
            write_json(Path(tmp) / "policy.json", {"id": "a", "contextCompactor": {"component": "standard"},
                       "taskMemory": {"visibility": "HIDDEN", "version": "FIXED", "maxVersion": 6}})
            with self.assertRaises(ValueError):
                _policy(Path(tmp), branch, {"version": 5})

    def test_restore_missing_seed_foreign_seed_and_bad_cleanup(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            image = {"imageId": "snapshot", "baseImageId": "base", "registrationId": "r", "containerName": "a",
                     "dockerId": "c", "sha256": "hash", "definition": "same"}
            original = {"databaseId": "prefix", "sessionId": "s", "runId": "p", "workspace": "/x", "taskId": "t",
                        "schemaVersion": 12, "image": image}
            env = {"containerName": "a2", "registrationId": "r2", "dockerId": "different", "definition": "same"}
            observed = {"databaseId": "copy", "runs": [{"session_id": "s", "id": "new", "environments": [env]}]}
            write_json(directory / "restore.json", {**original, "databaseId": "copy", "sourceDatabaseId": "prefix"})
            write_json(directory / "cleanup.json", {"status": "CLEANED"})
            with self.assertRaises(FileNotFoundError):
                _restore(directory, original, original, observed)
            seed = {**image, "status": "ACTIVE", "sessionId": "s", "runId": "new", "registrationId": "r2",
                    "containerName": "a2"}
            write_json(directory / "seed.json", seed)
            with self.assertRaises(ValueError):
                _restore(directory, original, original, observed)
            write_json(directory / "seed.json", {**seed, "dockerId": "different"})
            _restore(directory, original, original, observed)
            observed["runs"][0]["environments"].append({**env, "dockerId": "lost"})
            with self.assertRaisesRegex(ValueError, "丢失"):
                _restore(directory, original, original, observed)
            observed["runs"][0]["environments"].pop()
            write_json(directory / "cleanup.json", {"status": "ERROR"})
            with self.assertRaises(ValueError):
                _restore(directory, original, original, observed)

    def test_both_trials_lose_eligibility_when_sharing_an_identity(self):
        trials = [{"trialId": key, "databaseId": key, "requestIds": ["duplicated"], "validity": "VALID"}
                  for key in ("first", "second")]
        _identities(trials)
        self.assertEqual([row["validity"] for row in trials], ["INVALID", "INVALID"])


if __name__ == "__main__":
    unittest.main()
