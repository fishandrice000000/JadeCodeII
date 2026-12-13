import hashlib
import os
import signal
import sqlite3
import stat
import subprocess
import tarfile
import tempfile
import unittest
from contextlib import closing, contextmanager
from pathlib import Path
from unittest.mock import Mock, patch

from eval.engine.files import ROOT, file_digest, read_json, write_json
from eval.engine.trial import grade_trial, run_sessions
from eval.fork import checkpoint, runner, service, workspace


class WorkspaceTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.source = self.root / "checkpoint"
        self.identifier = "1" * 32

    def test_full_tree_and_owned_round_trip(self):
        digest = None
        packed = self.root / "sealed.tar"
        with workspace.exclusive(self.source, self.identifier, create=True) as slot:
            slot.claim("capture")
            slot.path.mkdir()
            slot.record_workspace()
            (slot.path / ".git").mkdir()
            (slot.path / ".git/index").write_bytes(b"index")
            binary = slot.path / ".ignored"
            binary.write_bytes(b"\0fixture")
            binary.chmod(0o640)
            os.link(binary, slot.path / "linked")
            (slot.path / "symbolic").symlink_to(".ignored")
            workspace.pack(slot.path, packed)
            digest = file_digest(packed)
            slot.clear("capture")

        for branch in ("one", "two"):
            with workspace.exclusive(self.source, self.identifier) as slot:
                slot.claim(branch)
                workspace.restore(packed, slot, digest)
                restored = slot.path / ".ignored"
                self.assertEqual((slot.path / ".git/index").read_bytes(), b"index")
                self.assertEqual(restored.read_bytes(), b"\0fixture")
                self.assertEqual(stat.S_IMODE(restored.stat().st_mode), 0o640)
                self.assertEqual((slot.path / "symbolic").readlink(), Path(".ignored"))
                self.assertEqual((slot.path / "linked").stat().st_ino, restored.stat().st_ino)
                restored.write_bytes(b"branch-private")
                slot.clear(branch)
        self.assertEqual(file_digest(packed), digest)

    def test_ownership_lock_and_cleanup_failure_keep_workspace(self):
        with workspace.exclusive(self.source, self.identifier, create=True) as slot:
            with self.assertRaisesRegex(ValueError, "正在被其他进程使用"):
                with workspace.exclusive(self.source, self.identifier):
                    self.fail("second exclusive lock acquired")
            slot.claim("owner")
            slot.path.mkdir()
            slot.record_workspace()
            evidence = Mock()
            evidence.cleanup.side_effect = RuntimeError("cleanup failed")
            result = {"errors": []}
            self.assertFalse(runner._finish(None, evidence, slot, "owner", self.source, "", result, can_cleanup=True))
            self.assertEqual(result["errors"][0]["phase"], "cleanup")
            self.assertTrue(slot.path.is_dir())
        with workspace.exclusive(self.source, self.identifier) as slot:
            with self.assertRaisesRegex(ValueError, "遗留运行现场"):
                slot.claim("other")

    def test_restore_refuses_malformed_shape_and_wrong_digest(self):
        packed = self.root / "outside.tar"
        with tarfile.open(packed, "w") as archive:
            member = tarfile.TarInfo("workspace")
            member.type = tarfile.DIRTYPE
            archive.addfile(member)
            member = tarfile.TarInfo("workspace/../../outside")
            archive.addfile(member)
        with workspace.exclusive(self.source, self.identifier, create=True) as slot:
            slot.claim("test")
            with self.assertRaisesRegex(ValueError, "摘要不匹配"):
                workspace.restore(packed, slot, "0" * 64)
            with self.assertRaisesRegex(ValueError, "无效或重复路径"):
                workspace.restore(packed, slot, file_digest(packed))
            self.assertFalse(slot.path.exists())
            slot.clear("test")


class ProcessEvidenceTest(unittest.TestCase):
    def test_state_timeout_kills_only_owned_process_group_and_keeps_state_uncertain(self):
        with tempfile.TemporaryDirectory() as path, patch("eval.fork.service.subprocess.Popen") as launch, patch(
                "eval.fork.service.os.killpg") as kill:
            root = Path(path)
            compiled = Mock()
            process = launch.return_value.__enter__.return_value
            process.pid = 42
            process.wait.side_effect = subprocess.TimeoutExpired("docker-state", 180)
            with self.assertRaisesRegex(service.StateUnconfirmed, "Docker 结果未确认") as caught:
                service.state(compiled, "derive", root, root, "session", root / "state.log")
            self.assertFalse(runner._can_cleanup(caught.exception))
            self.assertTrue(launch.call_args.kwargs["start_new_session"])
            kill.assert_called_once_with(42, signal.SIGKILL)

    def test_build_detects_source_drift_and_changed_class(self):
        with tempfile.TemporaryDirectory() as path, patch("eval.fork.service.plan.fingerprint") as fingerprint:
            root = Path(path)
            classes = tuple(root / name for name in ("core", "tests", "fork"))
            for directory in classes:
                directory.mkdir()
            before = {"core": "source", "extensions": "fork"}
            fingerprint.return_value = before
            artifact = classes[0] / "Example.class"
            artifact.write_bytes(b"compiled")
            compiled = service.JavaBuild(classes, (), before)
            self.assertEqual(compiled.fingerprint()["core"], "source")
            fingerprint.return_value = {**before, "core": "changed"}
            with self.assertRaisesRegex(ValueError, "源码快照不一致"):
                compiled.fingerprint()
            fingerprint.return_value = before
            artifact.write_bytes(b"modified")
            with self.assertRaisesRegex(ValueError, "类文件或依赖已变化"):
                compiled.fingerprint()


class MessageRangeTest(unittest.TestCase):
    def test_preserves_session_and_global_positions_without_resending_prefix(self):
        visited = []

        class Active:
            @contextmanager
            def session(self, number):
                self.number = number
                yield self

            def submit(self, prompt, receipt, persist):
                self_number = self.number
                visited.append((self_number, receipt["number"], receipt["promptNumber"], prompt))
                receipt["status"] = "ABORTED" if prompt == "e" else "COMPLETED"

        with tempfile.TemporaryDirectory() as path:
            root = Path(path)
            (root / "messages").mkdir()
            case = {"sessions": [["a", "b"], ["c", "d"], ["e"], ["f"]]}
            result = {"trialId": "branch", "stages": {"final": "NOT_REACHED"}, "errors": [],
                      "executionCompleted": False}
            run_sessions(case, Active(), root, None, None, root, result, lambda: None, first=4, through=5)
            self.assertEqual(visited, [(2, 4, 2, "d"), (3, 5, 1, "e")])
            self.assertEqual(sorted(path.name for path in (root / "messages").iterdir()), ["4.json", "5.json"])
            self.assertEqual(checkpoint.position(case, 4), {"number": 4, "sessionNumber": 2, "promptNumber": 2})
            grade_trial(case, root, result, {}, 30, first=4, through=5)
            self.assertEqual(read_json(root / "result.json")["status"], "RUN_ABORTED")


class CheckpointTest(unittest.TestCase):
    def setUp(self):
        parent = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.directory = parent / "checkpoint"
        self.directory.mkdir()
        identifier = "2" * 32
        case = {"id": "sample", "sessions": [["prefix", "suffix"]]}
        destination = str(workspace.runtime_path(self.directory, identifier) / "workspace")
        common = {"taskId": "task", "sessionId": "session", "workspace": destination}
        image_id = "sha256:" + "1" * 64
        gatekeeper = "sha256:" + "2" * 64
        self.record = {"id": identifier, "case": case, "afterMessage": 1, **common,
                       "lastMessage": checkpoint.position(case, 1), "nextMessage": checkpoint.position(case, 2),
                       "images": {"workspaceId": image_id, "gatekeeperId": gatekeeper}}
        settings = {"defaultSandboxImage": image_id}
        for name, data in {
            "manifest.json": {"case": case, "trialId": "prefix", "agent": "jade", "criteria": {"sha256": "grade"}},
            "result.json": {"trialId": "prefix", "executionCompleted": True, "errors": []},
            "cleanup.json": {"status": "CLEANED", "errors": []},
            "sandbox.json": {"schemaVersion": 12, "databaseId": "prefix-db", "runId": "run", "image": None, **common},
            "service.json": settings, "effective.json": {"id": "prefix", "settings": settings},
            "policy.json": {"id": "prefix"},
            "drain.json": {"status": "COMPLETE", "pendingTasks": [], "blockedExecution": [], "rounds": 0,
                           "modelAttemptsBefore": 0, "modelAttemptsAfter": 0, "versions": {"task": 1},
                           "sessions": [{"sessionId": "session", "taskId": "task", "registeredThrough": 1,
                                         "latestEvidence": 1, "coveredThrough": 1}]},
        }.items():
            write_json(self.directory / name, data)
        (self.directory / checkpoint.WORKSPACE).write_bytes(b"workspace")
        (self.directory / "messages").mkdir()
        digest = hashlib.sha256(b"prefix").hexdigest()
        write_json(self.directory / "messages/1.json", {**checkpoint.position(case, 1), "trialId": "prefix",
            "requestId": "request", "status": "COMPLETED", "bodySha256": digest,
            "native": {"runId": "run", "messageId": "message", "sessionId": "session", "taskId": "task",
                       "evidence": checkpoint.TRACE, "requestId": "request", "bodySha256": digest}})
        script = ROOT / "src/main/resources/sqlite-schema.sql"
        with closing(sqlite3.connect(self.directory / checkpoint.TRACE)) as db:
            db.executescript(script.read_text(encoding="utf-8"))
            db.executescript("""
                PRAGMA user_version=12;
                INSERT INTO service_state VALUES (1,'prefix-db',NULL);
                INSERT INTO tasks VALUES ('task',1,1);
                INSERT INTO task_versions VALUES ('task',1,1,'goal','[]','[]','{}','fixture','[]',0,0,1);
                INSERT INTO executor_runs(id,session_id,run_no,accepted_order,status,phase,reply_limit,authorization_mode,
                    accepted_at,started_at,finished_at) VALUES ('run','session',1,1,'COMPLETED','WORK',1,'NORMAL',1,1,2);
                INSERT INTO session_input_messages(id,session_id,original_executor_run_id,message_no,source,body,
                    client_request_id,evidence_sequence) VALUES ('message','session','run',1,'USER','prefix','request',1);
                INSERT INTO task_rollout_requests(id,task_id,session_id,after_evidence_sequence,through_evidence_sequence,
                    baseline_version,topic_budget_tokens,completed,completed_version,created_order)
                    VALUES ('rollout','task','session',0,1,1,5,1,1,1);
                """)
            db.execute("INSERT INTO sessions(id,workspace_path,task_id,rollout_registered_through) VALUES ('session',?,'task',1)",
                       (destination,))
            db.commit()

    def test_inspect_rejects_changed_grading_manifest_and_checkpoint(self):
        checkpoint.publish(self.directory, self.record)
        self.assertEqual(checkpoint.inspect(self.directory), self.record)
        manifest = self.directory / "manifest.json"
        write_json(manifest, {**read_json(manifest), "criteria": {"sha256": "different"}})
        with self.assertRaisesRegex(ValueError, "资源摘要不匹配: manifest.json"):
            checkpoint.inspect(self.directory)
        manifest = self.directory / checkpoint.MANIFEST
        write_json(manifest, {**read_json(manifest), "taskId": "another"})
        with self.assertRaisesRegex(ValueError, "发布清单摘要不匹配"):
            checkpoint.inspect(self.directory)

    def test_publish_rejects_unfinished_drain_without_sealing(self):
        path = self.directory / "drain.json"
        write_json(path, {**read_json(path), "status": "FAILED"})
        with self.assertRaisesRegex(ValueError, "缺少已排空"):
            checkpoint.publish(self.directory, self.record)
        self.assertFalse((self.directory / checkpoint.MANIFEST).exists())
