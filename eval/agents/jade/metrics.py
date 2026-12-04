"""从 JadeCode II 执行数据库提取可重算的 Benchmark 指标。"""

import json
import shutil
import sqlite3
import tempfile
from collections import defaultdict
from contextlib import closing
from pathlib import Path


def open_trace(path):
    db = sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)
    db.row_factory = sqlite3.Row
    return db


def snapshot(source, destination):
    with closing(open_trace(source)) as live, closing(sqlite3.connect(destination)) as saved:
        live.backup(saved)


def snapshot_after_exit(source, destination, *, preserve_raw=True):
    """服务退出后保留原始文件，允许 SQLite 在临时副本上恢复热日志。"""
    sidecars = [source.with_name(source.name + suffix) for suffix in ("-journal", "-wal", "-shm")]
    files = [source, *(path for path in sidecars if path.is_file())]
    if not preserve_raw and len(files) == 1:
        snapshot(source, destination)
        return
    raw = destination.with_suffix(".raw")
    raw.mkdir()
    for path in files:
        shutil.copyfile(path, raw / path.name)
    with tempfile.TemporaryDirectory(prefix=".sqlite-recovery-", dir=destination.parent) as temporary:
        work = Path(temporary)
        for path in files:
            # -shm 是 WAL 索引。保留现场原件，恢复副本由 SQLite 重建索引。
            if path != sidecars[-1]:
                shutil.copyfile(raw / path.name, work / path.name)
        recovered = work / source.name
        backup = work / "snapshot.sqlite"
        with (closing(sqlite3.connect(recovered.as_uri() + "?mode=rw", uri=True)) as writable,
              closing(sqlite3.connect(backup)) as saved):
            writable.backup(saved)
            saved.execute("PRAGMA journal_mode=DELETE").fetchone()
        backup.replace(destination)


def rows(db, sql, *args):
    return [dict(row) for row in db.execute(sql, args)]


def duration(start, finish):
    return finish - start if start is not None and finish is not None else None


def evidence_end(db, run_id):
    """定位上一 Session 交付后应纳入 Task 维护的最后一条证据。"""
    return db.execute("""
        WITH executor_replies AS (
            SELECT m.id, m.evidence_sequence
            FROM executor_turns t JOIN model_replies m ON m.executor_turn_id = t.id
            WHERE t.executor_run_id = ?
        )
        SELECT max(evidence_sequence) FROM (
            SELECT evidence_sequence FROM session_input_messages WHERE original_executor_run_id = ?
            UNION ALL SELECT evidence_sequence FROM executor_replies
            UNION ALL
            SELECT r.evidence_sequence
            FROM executor_replies m
            JOIN agent_tool_calls c ON c.model_reply_id = m.id
            JOIN agent_tool_results r ON r.tool_call_id = c.id
            UNION ALL
            SELECT r.evidence_sequence
            FROM verifier_runs v JOIN verifier_reports r ON r.verifier_run_id = v.id
            WHERE v.executor_run_id = ?
        )
    """, (run_id, run_id, run_id)).fetchone()[0]


def task_coverage(db, session_id, target):
    through = 0
    versions = []
    for request in db.execute("""
        SELECT after_evidence_sequence, through_evidence_sequence, completed_version
        FROM task_rollout_requests WHERE session_id = ? ORDER BY after_evidence_sequence
    """, (session_id,)):
        if request["after_evidence_sequence"] > through or request["completed_version"] is None:
            break
        through = request["through_evidence_sequence"]
        versions.append(request["completed_version"])
        if through >= target:
            break
    return {"coveredThrough": through, "publishedVersions": sorted(set(versions)),
            "coveredTarget": through >= target}


def model_usage(db, role, run_id):
    # 角色由代码固定，三个 Turn 表及其外键采用相同的命名规则。
    return rows(db, f"""
        SELECT count(t.id) AS turns, count(m.id) AS replies,
               coalesce(sum(t.attempt_count), 0) AS attempts,
               coalesce(sum(max(t.attempt_count - 1, 0)), 0) AS retries,
               count(m.input_tokens) AS measured_input_replies,
               sum(m.input_tokens) AS measured_input_tokens
        FROM {role}_turns t LEFT JOIN model_replies m ON m.{role}_turn_id = t.id
        WHERE t.{role}_run_id = ?
    """, run_id)[0]


TOKEN_FIELDS = ("input_tokens", "cache_read_tokens", "cache_write_tokens", "output_tokens")
TOKEN_USAGE_COUNTS = (
    "attempts", "retries", "ok_attempts", "failed_attempts", "missing_snapshots",
    "adopted_replies_missing_usage", "ok_missing_input_attempts", "cache_eligible_attempts",
    "cache_eligible_read_tokens", "cache_eligible_input_tokens",
)


def token_usage_totals(records):
    """合并用量小计，保留无已知值的列，并从合格 token 重算命中率。"""
    records = list(records)
    totals = {key: sum(item[key] for item in records) for key in TOKEN_USAGE_COUNTS}
    for field in TOKEN_FIELDS:
        reported = sum(item["reported_attempts"][field] for item in records)
        totals.setdefault("reported_attempts", {})[field] = reported
        totals[field] = sum(item[field] or 0 for item in records) if reported else None
    read = totals["cache_eligible_read_tokens"]
    total_input = totals["cache_eligible_input_tokens"]
    totals["cache_eligible_miss_tokens"] = total_input - read
    totals["cache_hit_rate"] = read / total_input if total_input else None
    return totals


def token_usage_groups(records, dimensions):
    groups = defaultdict(list)
    for record in records:
        groups[tuple(record[key] for key in dimensions)].append(record["totals"])
    return [
        {**dict(zip(dimensions, key)), "totals": token_usage_totals(totals)}
        for key, totals in sorted(groups.items())
    ]


def attempt_token_usage(attempt):
    completed = attempt["status"] == "OK"
    write = attempt["cache_write_tokens"]
    # DeepSeek 官方 Messages API 规定 Cache Write 恒为零。Go 走独立网关，沿用其实际字段。
    if write is None and attempt["provider"] == "deepseek":
        write = 0
    read = attempt["cache_read_tokens"]
    ordinary = attempt["input_tokens"]
    eligible = completed and ordinary is not None and read is not None and write is not None
    missing_snapshot = attempt["status"] is None
    return {
        "attempts": 1,
        "retries": int(attempt["attempt_no"] > 1),
        "ok_attempts": int(completed),
        "failed_attempts": int(not missing_snapshot and not completed),
        "missing_snapshots": int(missing_snapshot),
        "adopted_replies_missing_usage": int(missing_snapshot and attempt["adopted"]),
        "ok_missing_input_attempts": int(completed and not eligible),
        "cache_eligible_attempts": int(eligible),
        "cache_eligible_read_tokens": read if eligible else 0,
        "cache_eligible_input_tokens": ordinary + read + write if eligible else 0,
        "reported_attempts": {field: int(attempt[field] is not None) for field in TOKEN_FIELDS},
        **{field: attempt[field] for field in TOKEN_FIELDS},
    }


def read_token_usage(db):
    attempts = rows(db, """
        WITH registered_executor_turns AS (
            SELECT t.id,
                   row_number() OVER (PARTITION BY r.session_id ORDER BY r.run_no, t.turn_no) AS session_position,
                   row_number() OVER (PARTITION BY r.id ORDER BY t.turn_no) AS run_position
            FROM executor_turns t JOIN executor_runs r ON t.executor_run_id = r.id
            JOIN model_attempts first ON first.request_id = t.id
                 AND first.purpose = 'EXECUTOR' AND first.attempt_no = 1
        )
        SELECT a.provider, a.model, a.purpose, a.attempt_no, u.status,
               u.input_tokens, u.cache_read_tokens, u.cache_write_tokens, u.output_tokens,
               m.attempt_id IS NOT NULL AS adopted,
               CASE WHEN t.session_position = 1 THEN 'SESSION_FIRST'
                    WHEN t.run_position = 1 THEN 'RUN_FIRST'
                    WHEN t.id IS NOT NULL THEN 'RUN_CONTINUATION' END AS boundary
        FROM model_attempts a LEFT JOIN model_attempt_usage u ON u.attempt_id = a.attempt_id
        LEFT JOIN model_replies m ON m.attempt_id = a.attempt_id
        LEFT JOIN registered_executor_turns t ON a.purpose = 'EXECUTOR' AND t.id = a.executor_turn_id
    """)
    for attempt in attempts:
        attempt["kind"] = "RETRY" if attempt["attempt_no"] > 1 else "FIRST"
        attempt["totals"] = attempt_token_usage(attempt)
    return {
        "total": token_usage_totals(attempt["totals"] for attempt in attempts),
        "byProviderModelPurpose": token_usage_groups(attempts, ("provider", "model", "purpose")),
        "byAttemptKind": token_usage_groups(attempts, ("kind",)),
        "executorBoundaries": token_usage_groups(
            (attempt for attempt in attempts if attempt["boundary"] is not None), ("boundary",)),
    }


def batch_token_usage(reports):
    """汇总各试次的加法项。各组的命中率均从对应的合格 token 复算。"""
    return {
        "total": token_usage_totals(report["total"] for report in reports),
        "byProviderModelPurpose": token_usage_groups(
            (group for report in reports for group in report["byProviderModelPurpose"]),
            ("provider", "model", "purpose")),
        "byAttemptKind": token_usage_groups(
            (group for report in reports for group in report["byAttemptKind"]), ("kind",)),
        "executorBoundaries": token_usage_groups(
            (group for report in reports for group in report["executorBoundaries"]), ("boundary",)),
    }


def work_duration(db, run):
    states = rows(db, """
        SELECT json_extract(record_json, '$.status') AS status,
               json_extract(record_json, '$.phase') AS phase, created_at
        FROM session_replay_entries
        WHERE session_id = ? AND record_kind = 'run' AND record_id = ?
        ORDER BY commit_position
    """, run["session_id"], run["id"])
    if run["finished_at"] is None:
        return None
    if run["started_at"] is None:
        return 0
    return sum(after["created_at"] - before["created_at"] for before, after in zip(states, states[1:])
               if before["status"] == "RUNNING" and before["phase"] == "WORK")


def read_runs(db, task_id):
    runs = rows(db, """
        SELECT e.*, t.created_at AS first_request_at
        FROM executor_runs e JOIN sessions s ON s.id = e.session_id
        LEFT JOIN executor_turns t ON t.executor_run_id = e.id AND t.turn_no = 1
        WHERE s.task_id = ? ORDER BY e.accepted_order
    """, task_id)
    previous = None
    for run in runs:
        run.update(
            queued_ms=duration(run["accepted_at"], run["started_at"]),
            total_ms=duration(run["accepted_at"], run["finished_at"]),
            running_ms=duration(run["started_at"], run["finished_at"]),
            first_request_ms=duration(run["accepted_at"], run["first_request_at"]),
            prior_run_gap_ms=duration(previous["finished_at"], run["accepted_at"]) if previous else None,
            work_ms=work_duration(db, run),
            model=model_usage(db, "executor", run["id"]),
            quota_exhausted=run["status"] == "ABORTED" and run["status_reason"] == "回复额度已用尽",
        )
        verifications = rows(db, """
            SELECT v.id, v.status, v.status_reason, v.reply_limit, v.accepted_at, v.started_at, v.finished_at,
                   r.passed, r.summary
            FROM verifier_runs v LEFT JOIN verifier_reports r ON r.verifier_run_id = v.id
            WHERE v.executor_run_id = ? ORDER BY v.created_order
        """, run["id"])
        for verification in verifications:
            verification.update(
                elapsed_ms=duration(verification["accepted_at"], verification["finished_at"]),
                running_ms=duration(verification["started_at"], verification["finished_at"]),
                model=model_usage(db, "verifier", verification["id"]),
                quota_exhausted=verification["status"] == "ABORTED"
                and run["status_reason"] == "Verifier 回复额度已用尽",
            )
        run["verifications"] = verifications
        run["sandboxes"] = rows(db, """
            SELECT s.id, s.verifier_run_id, s.image_identity, s.network_tool_call_id
            FROM sandbox_registrations s LEFT JOIN verifier_runs v ON v.id = s.verifier_run_id
            WHERE coalesce(s.executor_run_id, v.executor_run_id) = ? ORDER BY s.registered_at, s.id
        """, run["id"])
        run["task_waits"] = [
            {**json.loads(row["record_json"]), "recordedAt": row["created_at"]}
            for row in db.execute("""
                SELECT record_json, created_at FROM session_replay_entries
                WHERE session_id = ? AND record_kind = 'task_context_wait'
                  AND json_extract(record_json, '$.runId') = ? ORDER BY commit_position
            """, (run["session_id"], run["id"]))
        ]
        run["tool_readbacks"] = rows(db, """
            SELECT t.turn_no, c.id, c.tool_name, c.arguments_json, r.status,
                   r.committed_at, (SELECT sum(a.finished_at - a.started_at)
                                    FROM agent_tool_attempts a WHERE a.tool_call_id = c.id) AS attempt_ms
            FROM executor_turns t JOIN model_replies m ON m.executor_turn_id = t.id
            JOIN agent_tool_calls c ON c.model_reply_id = m.id
            LEFT JOIN agent_tool_results r ON r.tool_call_id = c.id
            WHERE t.executor_run_id = ? AND c.tool_name IN
                ('read_task_memory', 'task_memory_search', 'search_task_memory', 'read_log', 'read_tool_result')
            ORDER BY t.turn_no, c.block_index
        """, run["id"])
        previous = run
    return runs


def collect(path):
    with closing(open_trace(path)) as db:
        tasks = rows(db, "SELECT id, current_version FROM tasks ORDER BY created_order")
        for task in tasks:
            task["runs"] = read_runs(db, task["id"])
            curations = rows(db, """
                SELECT c.id, c.base_version, c.status, c.status_reason, c.reply_limit,
                       c.started_at, c.finished_at, c.publication_status, c.publication_reason,
                       c.published_version, p.created_at AS publication_at
                FROM curator_runs c LEFT JOIN curator_run_replay_entries p
                  ON p.curator_run_id = c.id AND p.record_kind = 'publication'
                WHERE c.task_id = ? ORDER BY c.started_at, c.id
            """, task["id"])
            for curation in curations:
                curation["elapsed_ms"] = duration(curation["started_at"], curation["finished_at"])
                curation["model"] = model_usage(db, "curator", curation["id"])
                curation["quota_exhausted"] = curation["status"] == "ABORTED" and (
                    curation["status_reason"] or "").startswith("Memory Curator turn 额度耗尽:")
            task["curations"] = curations
        routes = rows(db, """
            WITH inputs AS (
                SELECT input_snapshot FROM executor_turns
                UNION ALL SELECT input_snapshot FROM verifier_turns
                UNION ALL SELECT input_snapshot FROM curator_turns
            )
            SELECT DISTINCT json_extract(input_snapshot, '$.options.provider') AS provider,
                            json_extract(input_snapshot, '$.options.model') AS model,
                            json_extract(input_snapshot, '$.options.reasoningEffort') AS reasoning_effort
            FROM inputs ORDER BY provider, model
        """)
        return {"schemaVersion": db.execute("PRAGMA user_version").fetchone()[0],
                "modelRoutes": routes, "tasks": tasks, "tokenUsage": read_token_usage(db)}
