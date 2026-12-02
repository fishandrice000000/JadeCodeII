"""Regression checks for interpreting the archived Executor request, independent of a model."""
import copy
import sqlite3
import unittest

from memory_report import input_counts, usage_at


class InputAuditTest(unittest.TestCase):
    def setUp(self):
        self.versions = {("t", 3): {"task_id": "t", "version": 3, "content_version": 2, "goal": "Migrate",
            "constraints": [], "memory": [
                {"topic": "atomic", "workspace": "/w", "text": "recover db", "readWhen": "on rollback"},
                {"topic": "other", "workspace": "/elsewhere", "text": "private", "readWhen": "later"}]}}
        self.directory = ("【Harness Task 自动快照】\nTask t 版本 3（内容版本 2）\n共享目标:\nMigrate\n共享约束:\n（无）\n"
                          "当前 Workspace (/w):\n- [atomic] on rollback\n共享记忆:\n（无）\n"
                          "按本目录版本调用 read_task_memory(version, scope, topic) 读取正文和证据。"
                          "scope 填 shared 或 Workspace 绝对路径。可用 search_task_memory(query) 搜索正文。\n"
                          "【Harness Task 自动快照结束】")
        self.message = {"role": "USER", "source": "HARNESS", "taskInjection": {"taskId": "t", "version": 3},
                        "content": [{"type": "text", "text": self.directory}]}

    def audit(self, messages, index=0):
        return input_counts({"messages": messages, "taskDirectoryIndex": index}, 9, "run", "turn",
                            self.versions, "/w")

    def test_directory_and_matched_tool_receipt_only(self):
        messages = [self.message, {"content": [
            {"type": "tool_call", "name": "read_file", "providerCallId": "a"},
            {"type": "tool_call", "name": "read_task_memory", "providerCallId": "b"}]},
            {"content": [{"type": "tool_result", "providerCallId": "a", "content": "unrelated"},
                         {"type": "tool_result", "providerCallId": "b", "content": "事实🐟"}]}]
        result = self.audit(messages)
        self.assertEqual(result["violations"], [])
        self.assertEqual(result["automaticChars"], len(self.directory))
        self.assertEqual(result["recallReceiptCharsInInput"], {"read_task_memory": 3})

    def test_rejects_stale_extra_or_foreign_scope_text(self):
        self.assertTrue(self.audit([self.message, self.message], index=1)["violations"])
        bad = copy.deepcopy(self.message)
        bad["content"][0]["text"] += "\n- [other] later"
        self.assertTrue(self.audit([bad])["violations"])
        self.assertTrue(self.audit([self.message], index=None)["violations"])
        bad = copy.deepcopy(self.message)
        bad["taskInjection"]["version"] = 2
        self.assertTrue(self.audit([bad])["violations"])

    def test_historical_v8_directory_and_search_receipt(self):
        directory = copy.deepcopy(self.message)
        directory["content"][0]["text"] = self.directory.replace("search_task_memory", "task_memory_search")
        calls = {"content": [{"type": "tool_call", "name": "task_memory_search", "providerCallId": "q"}]}
        results = {"content": [{"type": "tool_result", "providerCallId": "q", "content": "旧条目"}]}
        audit = input_counts({"messages": [directory, calls, results], "taskDirectoryIndex": 0}, 8,
                            "run", "turn", self.versions, "/w")
        self.assertFalse(audit["violations"])
        self.assertEqual({"task_memory_search": 3}, audit["recallReceiptCharsInInput"])

    def test_wall_clock_cutoff_excludes_later_usage_and_reports_missing_values(self):
        with sqlite3.connect(":memory:") as db:
            db.row_factory = sqlite3.Row
            db.executescript("""
                CREATE TABLE model_attempts(attempt_id TEXT, started_at INTEGER);
                CREATE TABLE model_attempt_usage(attempt_id TEXT, finished_at INTEGER, input_tokens INTEGER,
                    output_tokens INTEGER, cache_read_tokens INTEGER, cache_write_tokens INTEGER);
                INSERT INTO model_attempts VALUES ('a',10),('b',20),('c',301),('d',200);
                INSERT INTO model_attempt_usage VALUES ('a',300,8,2,30,0),('b',301,1,0,0,0),('d',230,NULL,NULL,NULL,NULL);
            """)
            at_cut = usage_at(db, 300)
            self.assertEqual((3, 2, 2, 40), tuple(at_cut[k] for k in (
                "attempts", "ended", "missingFinalUsage", "knownTokens")))
            self.assertEqual(41, usage_at(db, 301)["knownTokens"])

    def test_historical_v7_full_snapshots_preserve_repetition(self):
        snapshot = {"messages": [self.message, self.message]}
        result = input_counts(snapshot, 7, "run", "turn", self.versions, "/w")
        self.assertEqual(result["automaticBlocks"], 2)
        self.assertEqual(result["automaticChars"], 2 * len(self.directory))
        self.assertFalse(result["violations"])


if __name__ == "__main__":
    unittest.main()
