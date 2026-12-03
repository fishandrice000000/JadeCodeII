"""保护供应商流式断连与 Harness 自身失败的重试界线。"""
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

from run import Service


class ExternalRetryTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        root = Path(folder.name)
        self.service = Service(root, root, "off", root / "unused", root=root)
        self.service.database.parent.mkdir()
        with sqlite3.connect(self.service.database) as db:
            db.executescript("""
                CREATE TABLE executor_turns(id,executor_run_id,turn_no);
                CREATE TABLE model_attempts(attempt_id,request_id,attempt_no,executor_turn_id,purpose);
                CREATE TABLE model_attempt_usage(attempt_id,status);
                INSERT INTO executor_turns VALUES('t1','run-1',1),('t2','run-2',1);
                INSERT INTO model_attempts VALUES('a1','t1',1,'t1','EXECUTOR'),('a2','t2',1,'t2','EXECUTOR');
                INSERT INTO model_attempt_usage VALUES('a1','HTTP_200'),('a2','INVALID_RESPONSE');
            """)

    def classify(self, reason, run="run-1"):
        return self.service.external_failure({"runId":run, "terminal":{"reason":reason}})

    def test_stream_error_for_same_request_only(self):
        reason = "模型请求失败: REQUEST_FAILED: 模型服务拒绝请求 (HTTP 200): 200: " + json.dumps(
            {"type":"error","error":{"type":"api_error","message":"Network connection lost."}})
        self.assertEqual(self.classify(reason)["requestId"], "t1")
        for unrelated in (reason.replace("api_error","invalid_request_error"), reason.replace("Network connection lost.","Invalid schema."),
                          "模型输入窗口超限", reason.split("{")[0]+"invalid JSON"):
            self.assertIsNone(self.classify(unrelated))
        self.assertIsNone(self.classify(reason, run="run-2"))

    def test_retries_must_all_be_provider_errors(self):
        reason = "模型请求重试耗尽: t1 已尝试 2 次"
        with sqlite3.connect(self.service.database) as db:
            db.execute("UPDATE model_attempt_usage SET status='HTTP_429' WHERE attempt_id='a1'")
            db.execute("INSERT INTO model_attempts VALUES('retry','t1',2,'t1','EXECUTOR')")
            db.execute("INSERT INTO model_attempt_usage VALUES('retry','HTTP_503')")
        self.assertEqual(self.classify(reason)["statuses"], ["HTTP_429","HTTP_503"])
        with sqlite3.connect(self.service.database) as db:
            db.execute("UPDATE model_attempt_usage SET status='INVALID_RESPONSE' WHERE attempt_id='retry'")
        self.assertIsNone(self.classify(reason))


if __name__ == "__main__":
    unittest.main()
