"""Record the last Run and natural Task-maintenance drain in consistent SQLite read transactions."""
import json
import sqlite3
import time
from contextlib import closing

from prepare_case import bench

TOKENS = bench.metrics.TOKEN_FIELDS


def install_terminal_capture(database):
    """The first HTTP poll can already see a published R20. Capture the transition in the service transaction."""
    with closing(sqlite3.connect(database.as_uri() + "?mode=rw", uri=True)) as db:
        db.executescript("""
            BEGIN IMMEDIATE;
            CREATE TABLE benchmark_r20_terminal (
                runId TEXT PRIMARY KEY, runFinishedAtMs INTEGER NOT NULL, taskVersion INTEGER NOT NULL,
                pendingRollouts TEXT NOT NULL, pendingNotes TEXT NOT NULL, activeCurators TEXT NOT NULL,
                modelAttempts INTEGER NOT NULL, endedAttempts INTEGER NOT NULL, missingFinalUsage INTEGER NOT NULL,
                input_tokens INTEGER NOT NULL, cache_read_tokens INTEGER NOT NULL,
                cache_write_tokens INTEGER NOT NULL, output_tokens INTEGER NOT NULL
            );
            CREATE TRIGGER benchmark_r20_transition AFTER UPDATE OF status ON executor_runs
            WHEN NEW.status IN ('ABORTED','COMPLETED') AND OLD.status!=NEW.status
                 AND (SELECT count(*) FROM executor_runs)=20
            BEGIN
                INSERT INTO benchmark_r20_terminal
                SELECT NEW.id, NEW.finished_at, t.current_version,
                    (SELECT json_group_array(id) FROM task_rollout_requests WHERE task_id=t.id AND NOT completed),
                    (SELECT json_group_array(tool_call_id) FROM task_memory_notes WHERE task_id=t.id AND status='PENDING'),
                    (SELECT json_group_array(id) FROM curator_runs WHERE task_id=t.id
                     AND (status='RUNNING' OR publication_status='PENDING')),
                    (SELECT count(*) FROM model_attempts), (SELECT count(*) FROM model_attempt_usage),
                    (SELECT count(*) FROM model_attempts a LEFT JOIN model_attempt_usage u USING (attempt_id)
                     WHERE u.input_tokens IS NULL OR u.output_tokens IS NULL OR u.cache_read_tokens IS NULL
                     OR u.cache_write_tokens IS NULL),
                    (SELECT coalesce(sum(input_tokens),0) FROM model_attempt_usage),
                    (SELECT coalesce(sum(cache_read_tokens),0) FROM model_attempt_usage),
                    (SELECT coalesce(sum(cache_write_tokens),0) FROM model_attempt_usage),
                    (SELECT coalesce(sum(output_tokens),0) FROM model_attempt_usage)
                FROM tasks t JOIN sessions s ON s.task_id=t.id WHERE s.id=NEW.session_id;
            END;
            COMMIT;
        """)


def usage(db):
    columns = ", ".join(f"coalesce(sum(u.{field}), 0) AS {field}" for field in TOKENS)
    missing = " OR ".join(f"u.{field} IS NULL" for field in TOKENS)
    data = dict(db.execute(f"""
        SELECT count(a.attempt_id) AS attempts, count(u.attempt_id) AS ended,
               count(CASE WHEN {missing} THEN 1 END) AS missingFinalUsage, {columns}
        FROM model_attempts a LEFT JOIN model_attempt_usage u
          ON u.attempt_id=a.attempt_id
    """).fetchone())
    data["knownTokens"] = sum(data[f] for f in TOKENS)
    return data


def snapshot(database, task, runs, targets):
    with closing(bench.metrics.open_trace(database)) as db:
        db.execute("BEGIN")
        run = db.execute("SELECT status, finished_at FROM executor_runs WHERE id=?", (runs[-1]["runId"],)).fetchone()
        if run is None or run["status"] not in bench.TERMINAL:
            raise ValueError("R20 terminal missing from SQLite")
        observed = bench.observation.now_ms()
        if not targets:
            last = {r["sessionId"]: r["runId"] for r in runs}
            targets.update({session: bench.metrics.evidence_end(db, rid) for session, rid in last.items()})
        coverage = [{"sessionId": sid, "targetEvidence": target, **bench.metrics.task_coverage(db, sid, target)}
                    for sid, target in targets.items() if target is not None]
        rows = bench.metrics.rows
        pending = rows(db, """
            SELECT r.id, r.session_id, r.through_evidence_sequence, s.request_id IS NOT NULL AS has_summary
            FROM task_rollout_requests r LEFT JOIN task_rollout_summaries s ON s.request_id=r.id
            WHERE r.task_id=? AND NOT r.completed ORDER BY r.created_order
        """, task)
        notes = [r[0] for r in db.execute("""
            SELECT tool_call_id FROM task_memory_notes WHERE task_id=? AND status='PENDING' ORDER BY created_order
        """, (task,))]
        active = rows(db, """
            SELECT id, status, publication_status FROM curator_runs
            WHERE task_id=? AND (status='RUNNING' OR publication_status='PENDING') ORDER BY started_at
        """, task)
        incomplete = {r["id"] for r in pending}
        failures = []
        for row in rows(db, """
                SELECT id, status, status_reason, publication_status, publication_reason, frozen_materials FROM curator_runs
                WHERE task_id=? AND (status='ABORTED' OR publication_status IN ('REJECTED','STALE_BASE','FAILED'))
                ORDER BY started_at
                """, task):
            frozen = json.loads(row.pop("frozen_materials"))
            if incomplete.intersection(frozen["rolloutRequestIds"]) or set(notes).intersection(frozen["noteToolCallIds"]):
                failures.append(row)
        for entry in rows(db, """
            SELECT r.id, u.status FROM task_rollout_requests r JOIN model_attempts a ON a.rollout_request_id=r.id
            JOIN model_attempt_usage u ON u.attempt_id=a.attempt_id
            WHERE r.task_id=? AND NOT r.completed AND u.status!='OK'
              AND NOT EXISTS (SELECT 1 FROM task_rollout_summaries s WHERE s.request_id=r.id)
              AND a.attempt_no=(SELECT max(last.attempt_no) FROM model_attempts last WHERE last.request_id=a.request_id)
            """, task):
            failures.append(entry)
        current = usage(db)
        transition = db.execute("SELECT * FROM benchmark_r20_terminal WHERE runId=?", (runs[-1]["runId"],)).fetchone()
        if transition is None:
            raise ValueError("R20 transition evidence missing")
        transition = dict(transition)
        for name in ("pendingRollouts", "pendingNotes", "activeCurators"):
            transition[name] = json.loads(transition[name])
        at_end = {key: transition.pop(key) for key in TOKENS}
        at_end.update(attempts=transition.pop("modelAttempts"), ended=transition.pop("endedAttempts"),
                      missingFinalUsage=transition.pop("missingFinalUsage"), knownTokens=sum(at_end.values()))
        transition["usage"] = at_end
        return {"runId": runs[-1]["runId"], "runStatus": run["status"], "observedAtMs": observed,
                "runFinishedAtMs": run["finished_at"], "taskVersion": db.execute(
                    "SELECT current_version FROM tasks WHERE id=?", (task,)).fetchone()[0],
                "coverage": coverage, "pendingRollouts": pending, "pendingNotes": notes, "activeCurators": active,
                "unresolvedFailures": failures, "usage": current, "usageAtRunEnd": at_end,
                "atRunTransition": transition,
                "drained": (len(coverage) == len(targets) and all(c["coveredTarget"] for c in coverage)
                            and not (pending or notes or active) and current["ended"] == current["attempts"])}


class TaskDrain:
    def __init__(self, archive, seconds, comparison_seconds=None):
        self.path = archive / "task-maintenance.json"
        self.seconds = seconds
        self.comparison_seconds = comparison_seconds
        self.targets = {}
        self.deadline = None
        self.record = {"status": "NOT_REACHED", "observationLimitSeconds": seconds, "terminal": None,
                       "final": None, "elapsedMs": None, "tailUsage": None}

    def retain_comparison(self, point):
        if self.comparison_seconds is None or "comparison" in self.record:
            return
        elapsed = point["observedAtMs"] - point["runFinishedAtMs"]
        if point["drained"] or elapsed >= self.comparison_seconds * 1000:
            self.record["comparison"] = point
            bench.write_json(self.path, self.record)

    def terminal(self, database, progress):
        if len(progress["runs"]) != 20:
            return
        try:
            self.record["terminal"] = snapshot(database, progress["taskId"], progress["runs"], self.targets)
            self.deadline = time.monotonic() + self.seconds
            self.record["status"] = "OBSERVING"
        except (ValueError, OSError, sqlite3.Error) as failure:
            self.record.update(status="FAILED", error=str(failure))
        bench.write_json(self.path, self.record)

    def finish(self, database, progress, process):
        if self.deadline is not None and self.record["terminal"]:
            try:
                final = self.record["terminal"]
                first = True
                while True:
                    self.record["final"] = final
                    if process.poll() is not None:
                        self.record.update(status="FAILED", error=f"Service exited with {process.returncode}")
                        break
                    self.retain_comparison(final)
                    remaining = self.deadline - time.monotonic()
                    if final["drained"] and (first or remaining >= 0):
                        self.record["status"] = "DRAINED"
                        break
                    if remaining <= 0 and not first:
                        self.record["status"] = "FAILED" if final["unresolvedFailures"] else "PENDING"
                        break
                    if not first:
                        time.sleep(max(0, min(remaining, 0.2)))
                    first = False
                    final = snapshot(database, progress["taskId"], progress["runs"], self.targets)
            except (ValueError, OSError, sqlite3.Error) as failure:
                self.record.update(status="FAILED", error=str(failure))
        if self.record["final"]:
            final = self.record["final"]
            self.record["elapsedMs"] = final["observedAtMs"] - final["runFinishedAtMs"]
            self.record["tailUsage"] = {key: final["usage"][key] - value
                                        for key, value in final["usageAtRunEnd"].items()}
        bench.write_json(self.path, self.record)
        return {"status": self.record["status"], "receipt": self.path.name}
