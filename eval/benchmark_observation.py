"""低频采集长程试次的进度、用量与资源，保留 Run 诊断证据。"""

import json
import os
import shutil
import sqlite3
import subprocess
import time
from contextlib import closing
from pathlib import Path

import benchmark_metrics as metrics


SAMPLE_INTERVAL = 60
RUN_NOTICE_SECONDS = 1800


def now_ms():
    return time.time_ns() // 1_000_000


def local_environment():
    """评测用的子进程不使用模型凭据。"""
    return {key: value for key, value in os.environ.items()
            if key not in {"DEEPSEEK_API_KEY", "OPENCODE_GO_API_KEY", "JADECODEII_CONFIG"}}


def read_activity(db, run_id):
    run, = metrics.rows(db, """
        SELECT id, session_id, status, phase, accepted_at, status_reason, abort_intent, finished_at
        FROM executor_runs WHERE id = ?
    """, run_id)
    model = metrics.rows(db, """
        SELECT a.attempt_id, a.request_id, a.attempt_no, a.purpose, a.started_at,
               u.finished_at, u.status AS outcome, m.committed_at AS reply_at
        FROM model_attempts a LEFT JOIN model_attempt_usage u USING (attempt_id)
        LEFT JOIN model_replies m USING (attempt_id)
        LEFT JOIN executor_turns e ON e.id = a.executor_turn_id
        LEFT JOIN verifier_turns t ON t.id = a.verifier_turn_id
        LEFT JOIN verifier_runs v ON v.id = t.verifier_run_id
        WHERE coalesce(a.executor_run_id, e.executor_run_id, v.executor_run_id) = ?
        ORDER BY a.started_at DESC, a.attempt_no DESC LIMIT 1
    """, run_id)
    tools = metrics.rows(db, """
        SELECT c.id, c.tool_name, v.id AS verification_id, a.attempt_no, a.started_at, a.finished_at,
               a.outcome, r.committed_at AS result_at, r.status AS result_status,
               p.requested_at AS approval_at, p.decision, p.decided_at
        FROM agent_tool_calls c JOIN model_replies m ON m.id = c.model_reply_id
        LEFT JOIN executor_turns e ON e.id = m.executor_turn_id
        LEFT JOIN verifier_turns t ON t.id = m.verifier_turn_id
        LEFT JOIN verifier_runs v ON v.id = t.verifier_run_id
        LEFT JOIN agent_tool_results r ON r.tool_call_id = c.id
        LEFT JOIN agent_tool_approvals p ON p.tool_call_id = c.id
        LEFT JOIN agent_tool_attempts a ON a.tool_call_id = c.id AND a.attempt_no = (
            SELECT max(attempt_no) FROM agent_tool_attempts WHERE tool_call_id = c.id
        )
        WHERE coalesce(e.executor_run_id, v.executor_run_id) = ?
        ORDER BY coalesce(r.committed_at, a.finished_at, a.started_at, p.requested_at, m.committed_at) DESC,
                 c.block_index DESC LIMIT 1
    """, run_id)
    last_event = db.execute("""
        SELECT created_at, record_kind, record_id FROM session_replay_entries WHERE session_id = ?
        AND (record_id = ? OR json_extract(record_json, '$.runId') = ?)
        ORDER BY commit_position DESC LIMIT 1
    """, (run["session_id"], run_id, run_id)).fetchone()
    run.update(latestReplay=dict(last_event) if last_event else None,
               latestModel=model[0] if model else None, latestTool=tools[0] if tools else None)
    times = [run["accepted_at"], run["finished_at"], last_event["created_at"] if last_event else None]
    for item, fields in ((run["latestModel"], ("started_at", "finished_at", "reply_at")),
                         (run["latestTool"], ("started_at", "finished_at", "result_at", "approval_at", "decided_at"))):
        if item:
            times.extend(item[key] for key in fields)
    run["lastProgressAtMs"] = max(value for value in times if value is not None)
    run["activity"] = activity_kind(run)
    return run


def activity_kind(run):
    if run["status"] != "RUNNING":
        return run["status"]
    if run["abort_intent"]:
        return "STOPPING"
    tool = run["latestTool"]
    if tool and tool["result_at"] is None:
        if tool["approval_at"] is not None and tool["decision"] is None:
            return "AWAITING_APPROVAL"
        if tool["started_at"] is not None and tool["finished_at"] is None:
            return "TOOL_IN_FLIGHT"
    model = run["latestModel"]
    if model and model["finished_at"] is None and model["reply_at"] is None:
        return "MODEL_RETRY" if model["attempt_no"] > 1 else "MODEL_IN_FLIGHT"
    if model and model["outcome"] not in {"OK", None} and model["reply_at"] is None:
        return "AFTER_MODEL_FAILURE"
    return "NO_IN_FLIGHT_RECORD"


def live_usage(db):
    return metrics.rows(db, """
        SELECT count(*) AS attempts, sum(u.input_tokens) AS input_tokens,
               sum(u.cache_read_tokens) AS cache_read_tokens, sum(u.cache_write_tokens) AS cache_write_tokens,
               sum(u.output_tokens) AS output_tokens, count(*) - count(u.attempt_id) AS missing_snapshots,
               count(CASE WHEN a.attempt_no > 1 THEN 1 END) AS retries
        FROM model_attempts a LEFT JOIN model_attempt_usage u USING (attempt_id)
    """)[0]


def container_states(names):
    if not names:
        return {}
    result = subprocess.run(["docker", "ps", "-a", "--format", "{{.Names}}\t{{.State}}"], check=True,
                            capture_output=True, text=True, timeout=10, env=local_environment())
    running = dict(line.split("\t", 1) for line in result.stdout.splitlines())
    return {name: running.get(name, "absent") for name in sorted(names)}


def resident_kib(pid):
    with Path(f"/proc/{pid}/status").open(encoding="utf-8") as status:
        return next((int(line.split()[1]) for line in status if line.startswith("VmRSS:")), None)


class TrialObservation:
    def __init__(self, archive, database, result, save_progress):
        self.archive = archive
        self.database = database
        self.result = result
        self.save_progress = save_progress
        self.next_sample = 0
        self.names = set()
        self.notified = set()
        self.active_run = None
        self.notice_at = None
        result["runNotices"] = []

    def accepted(self, run):
        self.active_run = run["runId"]
        self.notice_at = time.monotonic() + max(0, RUN_NOTICE_SECONDS - (now_ms() - run["acceptedAtMs"]) / 1000)
        current = self.result.setdefault("activity", {})
        current.update(runId=self.active_run, startedAtMs=run["acceptedAtMs"], status="ACCEPTED", phase=None,
                       lastProgressAtMs=run["acceptedAtMs"], elapsedMs=max(0, now_ms() - run["acceptedAtMs"]))

    def poll(self, process, latest):
        if self.active_run is None:
            return
        clock = time.monotonic()
        reached = self.active_run not in self.notified and clock >= self.notice_at
        current = self.result["activity"]
        if latest and (current["status"], current["phase"]) != (latest["status"], latest.get("phase")):
            current.update(status=latest["status"], phase=latest.get("phase"),
                           elapsedMs=max(0, now_ms() - current["startedAtMs"]))
            self.save_progress()
        if latest and latest["status"] in {"COMPLETED", "ABORTED"}:
            self.active_run = None
            return
        if reached or clock >= self.next_sample:
            sample = self.sample("PERIODIC", process, latest is not None)
            if reached:
                activity = sample.get("run")
                if activity and activity["status"] in {"COMPLETED", "ABORTED"}:
                    return
                notice = {"runId": self.active_run, "atMs": sample["atMs"], "afterSeconds": RUN_NOTICE_SECONDS,
                          "activity": activity, "errors": sample["errors"]}
                self.result["runNotices"].append(notice)
                self.notified.add(self.active_run)
                self.save_progress()
                print(f"{self.result['trialId']} {self.active_run} 已运行 {RUN_NOTICE_SECONDS // 60} 分钟，继续观察",
                      flush=True)

    def sample(self, event, process, reachable=None, *, run_id=None, snapshot=None):
        path = self.database if self.database.exists() else self.archive / "trace.sqlite"
        pid = process.pid if process is not None else None
        code = process.poll() if process is not None else None
        at = now_ms()
        result = {"atMs": at, "event": event, "pid": pid, "exitCode": code,
                  "httpReachable": reachable, "errors": []}
        if run_id is not None:
            result["runId"] = run_id

        def capture(label, action):
            try:
                result[label] = action()
            except (OSError, ValueError, sqlite3.Error, subprocess.SubprocessError) as error:
                result["errors"].append({"source": label, "message": str(error)})

        if pid is not None and code is None:
            capture("rssKiB", lambda: resident_kib(pid))
        capture("diskFreeBytes", lambda: shutil.disk_usage(self.database.parent if path == self.database
                                                          else self.archive).free)
        if path.is_file():
            capture("databaseBytes", lambda: sum(file.stat().st_size for file in path.parent.glob(path.name + "*")))
        query_path = snapshot or path
        if (snapshot is None and code is not None and path == self.database
                and path.with_name(path.name + "-journal").is_file()):
            # 退出后的热回滚日志交给快照流程处理，采样用已经可读的归档。
            query_path = self.archive / "trace.sqlite"
        if query_path.is_file():
            try:
                with closing(metrics.open_trace(query_path)) as db:
                    if self.active_run is not None:
                        capture("run", lambda: read_activity(db, self.active_run))
                    capture("usage", lambda: live_usage(db))
                    registered = metrics.rows(db, "SELECT container_name FROM sandbox_registrations")
                    result["registeredContainers"] = len(registered)
                    self.names.update(item["container_name"] for item in registered)
                    result["verifierCopies"] = metrics.rows(db, """
                        SELECT copy_state AS state, count(*) AS count FROM verifier_runs GROUP BY copy_state
                    """)
            except sqlite3.Error as error:
                result["errors"].append({"source": "database", "message": str(error)})
        capture("containers", lambda: container_states(self.names))
        with (self.archive / "resources.jsonl").open("a", encoding="utf-8") as output:
            output.write(json.dumps(result, ensure_ascii=False) + "\n")
        self.next_sample = time.monotonic() + SAMPLE_INTERVAL
        current = self.result["runs"][-1] if self.result["runs"] else {}
        sessions = self.result.get("sessionReceipts", ())
        accepted = current.get("acceptedAtMs")
        activity = self.result.setdefault("activity", {})
        activity.update(sample=result, sessionNumber=sessions[-1]["sessionNumber"] if sessions else None,
                        runId=self.active_run, elapsedMs=max(0, at - accepted) if self.active_run and accepted else None)
        if run := result.get("run"):
            activity.update(status=run["status"], phase=run["phase"], lastProgressAtMs=run["lastProgressAtMs"])
        elif event == "SESSION_START":
            activity.update(status=event, phase=None, startedAtMs=None, lastProgressAtMs=None)
        self.save_progress()
        return result
