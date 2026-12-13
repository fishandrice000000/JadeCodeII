"""在独立试次数据库中保存压缩证据，并从归档核对后续模型输入。"""

import json
import sqlite3
from contextlib import closing

from eval.agents.jade import metrics


SUMMARY_PREFIX = "上下文摘要:\n"


def install_capture(path):
    """Install capture on an initialized trial database before its first Run is accepted."""
    # 摘要表每个作用域只保留最新版本。两种写入都在发布的同一事务记录历史。
    publications = """
        INSERT INTO benchmark_compaction_publications(session_id, verifier_run_id, covered_through_turn_id,
                                                       summary_text, appendix_json, published_at, after_position, generation_id)
        VALUES (NEW.session_id, NEW.verifier_run_id,
                coalesce(NEW.covered_through_executor_turn_id, NEW.covered_through_verifier_turn_id),
                NEW.summary_text, NEW.appendix_json, CAST(unixepoch('subsec') * 1000 AS INTEGER),
            CASE WHEN NEW.verifier_run_id IS NULL THEN (
                SELECT count(*) FROM executor_turns t JOIN executor_runs r ON r.id=t.executor_run_id
                WHERE r.session_id=NEW.session_id
            ) ELSE (
                SELECT count(*) FROM verifier_turns WHERE verifier_run_id=NEW.verifier_run_id
            ) END, (
            SELECT request_id FROM model_attempts WHERE purpose = 'COMPACTION' AND attempt_no = 1
              AND (executor_turn_id = NEW.covered_through_executor_turn_id
                   OR verifier_turn_id = NEW.covered_through_verifier_turn_id)
            ORDER BY rowid DESC LIMIT 1
        ));
    """
    with closing(sqlite3.connect(path.as_uri() + "?mode=rw", uri=True, autocommit=True)) as db:
        db.execute("BEGIN IMMEDIATE")
        if db.execute("SELECT 1 FROM executor_runs LIMIT 1").fetchone():
            raise ValueError("摘要采集需要尚未受理 Run 的新试次库")
        db.executescript(f"""
            CREATE TABLE benchmark_compaction_generations (
                request_id TEXT PRIMARY KEY,
                previous_turn_id TEXT
            );
            CREATE TABLE benchmark_compaction_publications (
                publication_no INTEGER PRIMARY KEY,
                session_id TEXT,
                verifier_run_id TEXT,
                covered_through_turn_id TEXT NOT NULL,
                summary_text TEXT NOT NULL,
                appendix_json TEXT NOT NULL,
                published_at INTEGER NOT NULL,
                after_position INTEGER NOT NULL,
                generation_id TEXT NOT NULL
            );
            CREATE TRIGGER benchmark_compaction_generation AFTER INSERT ON model_attempts
            WHEN NEW.purpose = 'COMPACTION' AND NEW.attempt_no = 1 BEGIN
                INSERT INTO benchmark_compaction_generations VALUES (NEW.request_id, coalesce((
                    SELECT id FROM executor_turns WHERE NEW.executor_turn_id IS NOT NULL
                      AND executor_run_id = NEW.executor_run_id ORDER BY turn_no DESC LIMIT 1
                ), (
                    SELECT id FROM verifier_turns WHERE verifier_run_id = (
                        SELECT verifier_run_id FROM verifier_turns WHERE id = NEW.verifier_turn_id
                    ) ORDER BY turn_no DESC LIMIT 1
                )));
            END;
            CREATE TRIGGER benchmark_compaction_publish_first AFTER INSERT ON context_compaction_summaries BEGIN
                {publications}
            END;
            CREATE TRIGGER benchmark_compaction_publish_next AFTER UPDATE ON context_compaction_summaries BEGIN
                {publications}
            END;
            COMMIT;
        """)


def read_turns(db, role, owner):
    # 绑定 /goal 的工作请求及所有验收请求都在目标消息之后放置摘要。
    summary_path = ("CASE WHEN t.goal_message_id IS NULL THEN '$.messages[0]' ELSE '$.messages[1]' END"
                    if role == "executor" else "'$.messages[1]'")
    # 同一会话的 Turn 跨 Run 连续编号，验收拥有自己的 History。
    owner_filter = ("t.executor_run_id IN (SELECT id FROM executor_runs WHERE session_id=?)"
                    if role == "executor" else "t.verifier_run_id=?")
    return metrics.rows(db, f"""
        SELECT t.id AS requestId, t.{role}_run_id AS runId, row_number() OVER (ORDER BY t.rowid) AS position, t.turn_no AS turnNumber, t.created_at AS preparedAtMs,
               a.attempt_id AS firstAttemptId, a.started_at AS firstAttemptAtMs,
               m.id AS replyId, m.committed_at AS replyAtMs, m.input_tokens AS inputTokens,
               json_extract(t.input_snapshot, {summary_path}) AS summaryCandidate
        FROM {role}_turns t
        LEFT JOIN model_attempts a ON a.request_id = t.id AND a.purpose = ? AND a.attempt_no = 1
        LEFT JOIN model_replies m ON m.{role}_turn_id = t.id
        WHERE {owner_filter} ORDER BY t.rowid
    """, role.upper(), owner)


def agent_requests(db, role, turn_id):
    calls = metrics.rows(db, f"""
        SELECT c.id, c.tool_name, r.status FROM model_replies m
        JOIN agent_tool_calls c ON c.model_reply_id = m.id
        LEFT JOIN agent_tool_results r ON r.tool_call_id = c.id
        WHERE m.{role}_turn_id = ? ORDER BY c.block_index
    """, turn_id)
    # 主动触发要求紧邻批次所有工具结果已提交，且至少一个 compact_context 成功。
    if any(call["status"] is None for call in calls):
        return []
    return [call["id"] for call in calls if call["tool_name"] == "compact_context" and call["status"] == "SUCCESS"]


def read_generations(db, role, run_id):
    # 触发压缩的 Run 可以覆盖同一 Session 中更早的 Run。
    trigger = "a.executor_run_id" if role == "executor" else "t.verifier_run_id"
    generations = {}
    attempts = metrics.rows(db, f"""
        SELECT a.request_id AS requestId, a.attempt_id AS attemptId, a.attempt_no AS attemptNumber,
               a.started_at AS startedAtMs, u.finished_at AS finishedAtMs, u.status,
               g.previous_turn_id AS previousTurnId, t.id AS candidateTurnId, t.turn_no AS candidateTurnNumber,
               t.{role}_run_id AS coveredRunId
        FROM model_attempts a JOIN benchmark_compaction_generations g ON g.request_id = a.request_id
        JOIN {role}_turns t ON t.id = a.{role}_turn_id
        LEFT JOIN model_attempt_usage u ON u.attempt_id = a.attempt_id
        WHERE a.purpose = 'COMPACTION' AND {trigger} = ? ORDER BY a.rowid
    """, run_id)
    for attempt in attempts:
        request_id = attempt.pop("requestId")
        previous_turn = attempt.pop("previousTurnId")
        candidate = {"requestId": attempt.pop("candidateTurnId"), "turnNumber": attempt.pop("candidateTurnNumber"),
                     "runId": attempt.pop("coveredRunId")}
        if request_id not in generations:
            requested = agent_requests(db, role, previous_turn)
            generations[request_id] = {"requestId": request_id, "precedingTurnId": previous_turn,
                                       "candidateEnd": candidate, "agentToolCallIds": requested,
                                       "trigger": "AGENT" if requested else "AUTOMATIC", "attempts": []}
        generations[request_id]["attempts"].append(attempt)
    return generations


def count_turns(turns):
    return {"turns": len(turns), "attemptedTurns": sum(turn["firstAttemptId"] is not None for turn in turns),
            "repliedTurns": sum(turn["replyId"] is not None for turn in turns)}


def render_summary(body, appendix):
    """按正式请求中的顺序渲染正文与非空文件清单。"""
    sections = [body]
    for key, tag in (("readFiles", "read-files"), ("writtenFiles", "modified-files")):
        if appendix[key]:
            paths = "\n".join(appendix[key])
            sections.append(f"<{tag}>\n{paths}\n</{tag}>")
    return SUMMARY_PREFIX + "\n\n".join(sections)


def scope_history(db, role, owner):
    turns = read_turns(db, role, owner)
    summary_texts = {}
    for turn in turns:
        message = json.loads(turn.pop("summaryCandidate") or "null")
        if message and message["role"] == "USER" and message["source"] == "HARNESS":
            content = message["content"]
            if len(content) == 1 and content[0]["type"] == "text":
                text = content[0]["text"]
                if text.startswith(SUMMARY_PREFIX):
                    summary_texts[turn["requestId"]] = text
    owner_column = "session_id" if role == "executor" else "verifier_run_id"
    publications = metrics.rows(db, f"""
        SELECT publication_no AS publicationNumber, covered_through_turn_id AS coveredThroughTurnId,
               published_at AS publishedAtMs, summary_text AS text, appendix_json AS appendixJson,
               generation_id AS generationId, after_position AS afterPosition
        FROM benchmark_compaction_publications WHERE {owner_column} = ? ORDER BY publication_no
    """, owner)
    for index, publication in enumerate(publications):
        publication["appendix"] = json.loads(publication.pop("appendixJson"))
        expected = render_summary(publication["text"], publication["appendix"])
        # 即使相邻摘要完全相同，也只匹配本次发布后、下次发布前的请求。
        bound = publications[index + 1]["afterPosition"] if index + 1 < len(publications) else len(turns)
        uses = [turn for turn in turns[publication["afterPosition"]:bound]
                if summary_texts.get(turn["requestId"]) == expected]
        publication.update(
            firstPreparedRequest=next(iter(uses), None),
            firstRequest=next((turn for turn in uses if turn["firstAttemptId"] is not None), None),
            firstReply=next((turn for turn in uses if turn["replyId"] is not None), None),
        )
    return turns, publications


def scope_report(db, role, run_id, history):
    all_turns, all_publications = history
    turns = [turn for turn in all_turns if turn["runId"] == run_id]
    turn_numbers = {turn["requestId"]: turn["turnNumber"] for turn in turns}
    generations = read_generations(db, role, run_id)
    publications = []
    for item in all_publications:
        generation = generations.get(item["generationId"])
        if generation is None:
            continue
        publications.append({**item, "afterTurnNumber": turn_numbers.get(generation["precedingTurnId"], 0)})
    first = next((item["firstRequest"] for item in publications if item["firstRequest"]), None)
    after = count_turns(all_turns[first["position"] - 1:]) if first else None
    return {
        "runId": run_id,
        "peakInputTokens": max((turn["inputTokens"] for turn in turns if turn["inputTokens"] is not None), default=None),
        "turnCounts": count_turns(turns),
        "modelAttempts": sum(len(generation["attempts"]) for generation in generations.values()),
        "generations": list(generations.values()),
        "publications": publications,
        "firstRequest": first,
        "afterFirstRequest": after,
        "continued": any(item["firstReply"] for item in publications) or bool(after and after["attemptedTurns"]),
    }


def collect(path):
    """按触发 Run 归属压缩，在整个 Session 内追踪摘要首次进入模型请求的时间。"""
    with closing(metrics.open_trace(path)) as db:
        capture = db.execute("""
            SELECT count(*) FROM sqlite_schema WHERE type='table'
              AND name IN ('benchmark_compaction_generations', 'benchmark_compaction_publications')
        """).fetchone()[0] == 2
        runs = metrics.rows(db, """
            SELECT r.id, r.session_id, s.task_id, r.status, r.status_reason, r.accepted_at, r.finished_at
            FROM executor_runs r JOIN sessions s ON s.id = r.session_id ORDER BY r.accepted_order
        """)
        if capture:
            histories = {}
            for run in runs:
                session = run["session_id"]
                if session not in histories:
                    histories[session] = scope_history(db, "executor", session)
                run["executor"] = scope_report(db, "executor", run["id"], histories[session])
                verifiers = metrics.rows(db, """
                    SELECT v.id, v.status, v.status_reason, r.passed FROM verifier_runs v
                    LEFT JOIN verifier_reports r ON r.verifier_run_id = v.id
                    WHERE v.executor_run_id = ? ORDER BY created_order
                """, run["id"])
                run["verifiers"] = [{**v, **scope_report(db, "verifier", v["id"],
                                                       scope_history(db, "verifier", v["id"]))} for v in verifiers]
        return {"captureInstalled": capture, "runs": runs, "tokenUsage": metrics.read_token_usage(db)}
