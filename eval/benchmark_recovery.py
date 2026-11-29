"""核对 R16 的一次性 Verifier 退出，保存重启前后同一调用的证据。"""

import os
import sqlite3
import subprocess
import tarfile
from contextlib import closing
from pathlib import Path

import benchmark_metrics as metrics
from benchmark_observation import container_states, now_ms


FAULT_RUN = 16
FAULT_POINT = "AFTER_VERIFIER_TOOL_START_BEFORE_RESULT_COMMIT"
FAULT_EXIT = 86


def call_evidence(path, call_id):
    with closing(metrics.open_trace(path)) as db:
        identities = metrics.rows(db, """
            SELECT e.id AS runId, e.status AS runStatus, e.phase, e.session_id AS sessionId,
                   e.reply_limit AS executorLimit, e.accepted_at AS runAcceptedAtMs,
                   v.id AS verificationId, v.status AS verificationStatus, v.reply_limit AS verifierLimit,
                   v.copy_id AS copyId, v.copy_path AS copyPath, v.copy_state AS copyState,
                   t.id AS turnId, c.id AS toolCallId, c.tool_name AS toolName, s.workspace_path AS workspace
            FROM agent_tool_calls c JOIN model_replies m ON m.id = c.model_reply_id
            JOIN verifier_turns t ON t.id = m.verifier_turn_id JOIN verifier_runs v ON v.id = t.verifier_run_id
            JOIN executor_runs e ON e.id = v.executor_run_id JOIN sessions s ON s.id = e.session_id
            WHERE c.id = ?
        """, call_id)
        if not identities:
            raise ValueError("回执对应的 Tool Call 不属于已登记的 Verifier")
        state, = identities
        state["attempts"] = metrics.rows(db, """
            SELECT attempt_no, sandbox_id, started_at, finished_at, outcome, outcome_reason
            FROM agent_tool_attempts WHERE tool_call_id = ? ORDER BY attempt_no
        """, call_id)
        results = metrics.rows(db, """
            SELECT status, source, committed_at, evidence_sequence FROM agent_tool_results WHERE tool_call_id = ?
        """, call_id)
        state["result"] = results[0] if results else None
        state["registrations"] = metrics.rows(db, """
            SELECT id, container_name, working_directory, image_identity, registered_at
            FROM sandbox_registrations WHERE executor_run_id = ? OR verifier_run_id = ? ORDER BY registered_at, id
        """, state["runId"], state["verificationId"])
        state["committed"] = metrics.rows(db, """
            SELECT m.id AS replyId, r.tool_call_id AS resultId, CASE WHEN e.id IS NULL THEN 'verifier' ELSE 'executor' END AS role
            FROM model_replies m LEFT JOIN executor_turns e ON e.id = m.executor_turn_id
            LEFT JOIN verifier_turns v ON v.id = m.verifier_turn_id
            LEFT JOIN agent_tool_calls c ON c.model_reply_id = m.id
            LEFT JOIN agent_tool_results r ON r.tool_call_id = c.id
            WHERE e.executor_run_id = ? OR v.verifier_run_id = ? ORDER BY m.id, r.tool_call_id
        """, state["runId"], state["verificationId"])
        state["repliesUsed"] = {role: len({item["replyId"] for item in state["committed"] if item["role"] == role})
                                for role in ("executor", "verifier")}
        return state


def recovery_checks(before, after, data):
    identity_fields = ("runId", "sessionId", "runAcceptedAtMs", "verificationId", "copyId", "copyPath",
                       "executorLimit", "verifierLimit", "toolCallId")
    result = after["result"]
    before_replies = {row["replyId"] for row in before["committed"]}
    after_replies = {row["replyId"] for row in after["committed"]}
    before_results = {row["resultId"] for row in before["committed"] if row["resultId"] is not None}
    after_results = {row["resultId"] for row in after["committed"]}
    old_attempts = [(attempt["attempt_no"], attempt["started_at"], attempt["sandbox_id"])
                    for attempt in before["attempts"]]
    new_attempts = [(attempt["attempt_no"], attempt["started_at"], attempt["sandbox_id"])
                    for attempt in after["attempts"]]
    old_end = after["attempts"][len(old_attempts) - 1]["finished_at"] if len(new_attempts) >= len(old_attempts) else None
    resumed_at = (after["attempts"][len(old_attempts)]["started_at"] if len(new_attempts) > len(old_attempts)
                  else result["committed_at"] if result else None)
    return {
        "sameIdentityAndLimits": all(before[field] == after[field] for field in identity_fields),
        "preservedCommits": before_replies <= after_replies and before_results <= after_results
                            and new_attempts[:len(old_attempts)] == old_attempts,
        "copySeparate": data["copySeparate"],
        "oldContainersStopped": bool(data.get("oldContainersAtRunEnd")) and all(
            state in {"absent", "exited", "dead"} for state in data["oldContainersAtRunEnd"].values()),
        "oldAttemptClosedBeforeResume": old_end is not None and resumed_at is not None and old_end <= resumed_at,
        "originalToolResolved": bool(result and (result["status"] == "OUTCOME_UNKNOWN"
                                     or (len(new_attempts) > len(old_attempts)
                                         and result["status"] in {"SUCCESS", "FAILURE"}))),
        "originalRunCompleted": after["runStatus"] == "COMPLETED",
    }


class VerifierRestart:
    def __init__(self, directory, archive, database):
        self.directory = directory
        self.archive = archive / "recovery"
        self.archive.mkdir()
        self.database = database
        self.data = {"status": "NOT_REACHED", "targetRunNumber": FAULT_RUN, "point": FAULT_POINT, "restarts": 0}

    def generation_directory(self, resume):
        return "" if resume else self.directory

    def accepts_startup_exit(self):
        return False

    def arm(self, number):
        if number != FAULT_RUN:
            return
        temporary = self.directory / "next"
        temporary.write_text(FAULT_POINT + "\n", encoding="utf-8")
        os.replace(temporary, self.directory / "armed")
        self.data.update(status="ARMED", armedAtMs=now_ms())

    def capture_exit(self, process, receipt, save_workspace_patch):
        self.data.update(exitCode=process.returncode, oldPid=process.pid, exitObservedAtMs=now_ms())
        try:
            hit = self.directory / "hit"
            if hit.is_file():
                text = hit.read_text(encoding="utf-8")
                (self.archive / "hit").write_text(text, encoding="utf-8")
            else:
                text = ""
            if (self.data["status"] != "ARMED" or receipt["runNumber"] != FAULT_RUN
                    or process.returncode != FAULT_EXIT or not text):
                raise ValueError("进程退出与已登记的 R16 断点回执无法对齐")
            point, call_id, pid = text.splitlines()
            if point != FAULT_POINT or int(pid) != process.pid:
                raise ValueError("命中回执中的断点名或 PID 不符")
            snapshot = self.archive / "before-restart.sqlite"
            metrics.snapshot_after_exit(self.database, snapshot)
            state = call_evidence(snapshot, call_id)
            attempts = state["attempts"]
            if (state["runId"] != receipt["runId"] or state["sessionId"] != receipt["sessionId"]
                    or state["runStatus"] != "RUNNING" or state["phase"] != "VERIFICATION"
                    or state["verificationStatus"] != "RUNNING" or not attempts
                    or attempts[-1]["finished_at"] is not None or state["result"] is not None):
                raise ValueError("命中时数据库缺少原 Run 正在验收且已登记、未提交结果的 Tool Call")
        except (ValueError, OSError, sqlite3.Error) as error:
            self.data.update(status="UNEXPECTED_EXIT", error=str(error))
            raise RuntimeError(str(error)) from error

        self.data.update(status="HIT", hit={"pid": int(pid), "toolCallId": call_id, "verificationId": state["verificationId"],
                                           "runId": state["runId"]}, before=state)
        try:
            names = [row["container_name"] for row in state["registrations"]]
            self.data["containersBefore"] = container_states(names)
            save_workspace_patch(self.archive / "workspace.diff")
            copy = Path(state["copyPath"])
            if not copy.is_dir() or copy.is_symlink() or not copy.resolve().is_relative_to(self.database.parent):
                raise ValueError("验收副本不在试次状态目录内")
            self.data["copySeparate"] = not copy.resolve().is_relative_to(Path(state["workspace"]).resolve())
            with tarfile.open(self.archive / "verifier-copy.tar.gz", "w:gz") as output:
                output.add(copy, arcname="verifier-copy")
        except (ValueError, OSError, tarfile.TarError, subprocess.SubprocessError) as error:
            self.data.update(status="ERROR", error=str(error))
            raise
        finally:
            (self.directory / "armed").unlink(missing_ok=True)
        return snapshot, ()

    def restarted(self, process, address):
        self.data.update(status="RESTARTED", restarts=1, newPid=process.pid, newAddress=address, readyAtMs=now_ms())
        try:
            self.data["oldContainersAfterReady"] = container_states(self.data["containersBefore"])
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            self.data["containerCheckError"] = str(error)

    def accepted(self, run, number):
        if number == FAULT_RUN + 1 and self.data["restarts"]:
            self.data["followingRunId"] = run["runId"]

    def finished(self, number):
        if number != FAULT_RUN:
            return
        (self.directory / "armed").unlink(missing_ok=True)
        if self.data["status"] == "ARMED":
            self.data["status"] = "NOT_HIT"
            return
        if self.data["status"] != "RESTARTED":
            return
        before = self.data["before"]
        after = call_evidence(self.database, before["toolCallId"])
        self.data["after"] = after
        try:
            self.data["oldContainersAtRunEnd"] = container_states(self.data["containersBefore"])
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            self.data["containerEndCheckError"] = str(error)
        checks = self.data["checks"] = recovery_checks(before, after, self.data)
        self.data["status"] = "RECOVERED" if all(checks.values()) else "RECOVERY_FAILED"
