"""从归档重算长程实测报告，并保留来源可回查的 Task 正文证据。"""

import json
import re
import sqlite3
import statistics
from contextlib import closing

import benchmark_metrics as metrics
from benchmark_observation import SAMPLE_INTERVAL, read_activity
from benchmark_recovery import call_evidence, recovery_checks


# 原始需求、后续用到它的 Run、上一阶段交付、正文和官测的检索词。
MEMORY_RULES = (
    ("分包容量", (9,), (15, 16, 19, 20), "11", r"max_pack_bytes|分包.{0,12}(容量|大小|字节)",
     r"pack|oversized"),
    ("确定性 tar", (9, 10), (15, 16, 19, 20), "11",
     r"GNU[_ ]FORMAT|mtime\s*=\s*0|deterministic.{0,18}tar|确定性.{0,12}(tar|归档)", r"pack|checksum"),
    ("第三阶段分包例外", (15,), (16, 17), "15",
     r"does not use incremental|not tracked in destination state|分包.{0,16}(不.{0,5}增量|例外)",
     r"pack|dest_state"),
    ("第四阶段分包增量", (16, 17, 18, 19), (20,), "15",
     r"PACK_(LOADED|UNCHANGED|UPDATED|SKIP_UNCHANGED)|分包.{0,16}增量", r"pack|partial|rewrite|change"),
)
TASK_BODY = "【Harness Task 自动快照】"


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def patch_filename(stage):
    return "patch.diff" if stage == "final" else f"checkpoints/{stage}.diff"


def grades(archive, case, result, runs):
    stages = {}
    runs_by_id = {run["id"]: run for run in runs}
    receipts = result.get("runs", [])
    checkpoints = [(str(number), number) for number in case.get("gradeAfterRuns", ())]
    checkpoints.append(("final", sum(map(len, case["sessions"]))))
    for tag, number in checkpoints:
        grade_file = "grader/summary.json" if tag == "final" else f"checkpoints/{tag}/summary.json"
        patch = result.get("finalPatch") if tag == "final" else result.get("checkpointPatches", {}).get(tag)
        # 派生库含此前 Session 的 Run，阶段序号以本试次受理的请求为准。
        receipt_id = receipts[number - 1]["runId"] if number <= len(receipts) else None
        patch_id = patch.get("runId") if patch and patch.get("runNumber", number) == number else None
        if patch_id and receipt_id and patch_id != receipt_id:
            raise ValueError(f"阶段 {tag} 的补丁与请求回执属于不同 Run")
        run = runs_by_id.get(patch_id or receipt_id)
        status = result["graderStatus"] if tag == "final" else result["checkpointGrades"].get(tag)
        status = status or ("NOT_REACHED" if run is None or run["status"] != "COMPLETED" else "NOT_RUN")
        stages[tag] = {"runNumber": number, "runId": run["id"] if run else None, "status": status,
                       "patch": patch, "graded": read_json(archive / grade_file) if (archive / grade_file).is_file() else None,
                       "gradeEvidence": grade_file if (archive / grade_file).is_file() else None,
                       "verifications": run["verifications"] if run else []}
    return stages


def sessions_in_trace(db):
    return metrics.rows(db, """
        SELECT s.id AS sessionId, s.task_id AS taskId, s.workspace_path AS workspace,
               count(e.id) AS runCount FROM sessions s LEFT JOIN executor_runs e ON e.session_id = s.id
        GROUP BY s.id ORDER BY min(e.accepted_order), s.id
    """)


def run_summary(db, runs, notices):
    notice_by_run = {notice["runId"]: notice for notice in notices}
    entries = []
    for number, run in enumerate(runs, 1):
        activity = read_activity(db, run["id"])
        entries.append({"number": number, "id": run["id"], "sessionId": run["session_id"],
                        "status": run["status"], "reason": run["status_reason"], "phase": run["phase"],
                        "acceptedAtMs": run["accepted_at"], "finishedAtMs": run["finished_at"],
                        "durationMs": run["total_ms"], "lastProgress": activity,
                        "diagnostic": notice_by_run.get(run["id"])})
    completed = [entry["durationMs"] for entry in entries if entry["status"] == "COMPLETED"]
    p90 = None if not completed else (completed[0] if len(completed) == 1 else
                                      round(statistics.quantiles(completed, n=10, method="inclusive")[-1]))
    return {"completed": len(completed), "accepted": len(entries), "p90CompletedMs": p90,
            "longestFinishedMs": max((entry["durationMs"] for entry in entries if entry["durationMs"] is not None),
                                     default=None),
            "aborted": [entry["id"] for entry in entries if entry["status"] == "ABORTED"],
            "unfinished": [entry["id"] for entry in entries if entry["finishedAtMs"] is None],
            "runs": entries}


def matches(text, pattern):
    hits = []
    for line in text.splitlines():
        if match := pattern.search(line):
            hits.append(line[max(0, match.start() - 45):match.end() + 90].strip())
        if len(hits) == 4:
            break
    return hits


def relevant_inputs(db, messages, run_numbers):
    for number in run_numbers:
        origin = messages.get(number)
        if not origin:
            continue
        turns = metrics.rows(db, """
            SELECT t.id AS requestId, t.created_at AS assembledAtMs, t.input_snapshot,
                   (SELECT min(a.started_at) FROM model_attempts a WHERE a.executor_turn_id = t.id) AS firstAttemptAtMs
            FROM executor_turns t WHERE t.executor_run_id = ?
            ORDER BY t.turn_no
        """, origin["runId"])
        for turn in turns:
            yield number, turn, json.loads(turn.pop("input_snapshot"))["messages"]


def memory_review(db, archive, stages):
    user_messages = metrics.rows(db, """
        SELECT m.id AS messageId, r.id AS runId, r.session_id AS sessionId, m.body, m.evidence_sequence AS evidenceSequence
        FROM executor_runs r JOIN session_input_messages m ON m.original_executor_run_id = r.id AND m.source='USER'
        ORDER BY r.accepted_order, m.message_no
    """)
    messages = dict(enumerate(user_messages, 1))
    versions = {}
    for row in metrics.rows(db, """
        SELECT v.task_id AS taskId, v.version, v.content_version AS contentVersion, v.goal, v.constraints,
               v.memory, v.description, c.id AS curatorRunId, p.created_at AS publishedAtMs
        FROM task_versions v LEFT JOIN curator_runs c ON c.task_id = v.task_id AND c.published_version = v.version
        LEFT JOIN curator_run_replay_entries p ON p.curator_run_id = c.id AND p.record_kind = 'publication'
        ORDER BY v.task_id, v.version
    """):
        row["constraints"] = json.loads(row["constraints"])
        row["memory"] = json.loads(row["memory"])
        versions[(row["taskId"], row["version"])] = row

    used_versions = {}
    reviews = []
    for rule, source, follow, prior_stage, phrase, test_pattern in MEMORY_RULES:
        pattern = re.compile(phrase, re.IGNORECASE)
        tests = re.compile(test_pattern, re.IGNORECASE)
        associated = []
        for stage, data in stages.items():
            if official := data["graded"]:
                ids = [item for item in official["cases"] if tests.search(item.partition("::")[2])]
                if ids:
                    associated.append({"stage": stage, "evidence": data["gradeEvidence"], "caseIds": ids})
        reviewed = {"rule": rule, "expectedInRuns": list(follow), "modelSourceAttribution": "UNKNOWN",
                    "originMessages": [{"runNumber": n, **messages[n]} for n in source if n in messages],
                    "currentPromptMentions": [{"runNumber": n, "messageId": messages[n]["messageId"],
                                               "matches": matches(messages[n]["body"], pattern)}
                                              for n in follow if n in messages],
                    "candidateCode": None, "publishedVersionsWithMatches": [], "inputSnapshots": [],
                    "relatedOfficialCases": associated}
        for key, version in versions.items():
            body = {field: version[field] for field in ("goal", "constraints", "memory")}
            if found := matches(json.dumps(body, ensure_ascii=False, indent=2), pattern):
                reviewed["publishedVersionsWithMatches"].append({"taskId": key[0], "version": key[1], "matches": found})
                used_versions[key] = version
        patch = archive / patch_filename(prior_stage)
        if patch.is_file():
            with patch.open(encoding="utf-8", errors="replace") as stream:
                excerpts = []
                for line in stream:
                    if line.startswith("+") and not line.startswith("+++"):
                        excerpts.extend(matches(line[1:], pattern))
                    if len(excerpts) >= 4:
                        break
            reviewed["candidateCode"] = {"patch": patch_filename(prior_stage), "matches": excerpts}
        for number, turn, input_messages in relevant_inputs(db, messages, follow):
            evidence = []
            for index, message in enumerate(input_messages):
                body = "\n".join(block.get("text", block.get("content", "")) for block in message["content"]
                                 if block["type"] in {"text", "tool_result"})
                found = matches(body, pattern)
                reference = {"messageIndex": index, "source": message.get("source"), "role": message.get("role"),
                             "matches": found}
                if body.startswith(TASK_BODY):
                    version = message.get("taskInjection")
                    if not version and (marker := re.search(r"^Task (\S+) 版本 (\d+)", body, re.MULTILINE)):
                        version = {"taskId": marker[1], "version": int(marker[2])}
                    reference.update(kind="TASK_SNAPSHOT", taskVersion=version, renderedBody=body)
                    if version and (key := (version["taskId"], version["version"])) in versions:
                        used_versions[key] = versions[key]
                    evidence.append(reference)
                elif found:
                    evidence.append({**reference, "kind": "OTHER_INPUT"})
            if evidence or not any(previous["runNumber"] == number for previous in reviewed["inputSnapshots"]):
                reviewed["inputSnapshots"].append({"runNumber": number, **turn, "evidence": evidence,
                                                   "traceColumn": "executor_turns.input_snapshot"})
        reviews.append(reviewed)
    return {"rules": reviews, "taskVersions": list(used_versions.values()), "requiresContentReview": True}


def service_health(archive, generations):
    path = archive / "resources.jsonl"
    samples = []
    archive_errors = []
    if path.is_file():
        with path.open(encoding="utf-8") as lines:
            for number, line in enumerate(lines, 1):
                try:
                    samples.append(json.loads(line))
                except ValueError as error:
                    archive_errors.append({"line": number, "message": str(error)})
    spans = [{**generation, "readyToExitMs": metrics.duration(generation.get("readyAtMs"), generation.get("exitedAtMs"))}
             for generation in generations]
    gaps = [{"fromMs": before["atMs"], "toMs": after["atMs"], "pid": before["pid"]}
            for before, after in zip(samples, samples[1:]) if before["pid"] == after["pid"]
            and before["exitCode"] is None and after["atMs"] - before["atMs"] > 2 * SAMPLE_INTERVAL * 1000]
    last = samples[-1] if samples else {}
    return {"generations": spans, "sampleCount": len(samples), "samplingGaps": gaps, "sampleReadErrors": archive_errors,
            "unreachableDuringRun": [sample["atMs"] for sample in samples
                                     if sample["event"] == "PERIODIC" and sample["httpReachable"] is False],
            "sampleErrors": [{"event": sample["event"], "atMs": sample["atMs"], "errors": sample["errors"]}
                             for sample in samples if sample["errors"]],
            "containersAtCleanup": last.get("containers"), "stageSamples": [sample for sample in samples
                                                                              if sample["event"] != "PERIODIC"]}


def recovered(archive, data, trace, runs):
    if data.get("mode") == "RANDOM_SIGKILL":
        return random_recovery(archive, data, trace)
    if data.get("status") not in {"RECOVERED", "RECOVERY_FAILED"}:
        return data
    call_id = data["hit"]["toolCallId"]
    before = call_evidence(archive / "recovery/before-restart.sqlite", call_id)
    after = call_evidence(trace, call_id)
    checks = recovery_checks(before, after, data)
    following = runs[16] if len(runs) > 16 else None
    return {**data, "before": before, "after": after, "checks": checks,
            "status": "RECOVERED" if all(checks.values()) else "RECOVERY_FAILED",
            "followingRunId": following["id"] if following else None}


def run_events(db, run_id):
    return metrics.rows(db, """
        WITH attempts AS (
            SELECT a.*, a.rowid AS attempt_order, coalesce(e.id,t.id) AS turn_id, v.id AS verification_id
            FROM model_attempts a LEFT JOIN executor_turns e ON e.id=a.executor_turn_id
            LEFT JOIN verifier_turns t ON t.id=a.verifier_turn_id
            LEFT JOIN verifier_runs v ON v.id=t.verifier_run_id
            WHERE coalesce(a.executor_run_id,e.executor_run_id,v.executor_run_id)=?
        ), calls AS (
            SELECT c.*, a.verification_id FROM attempts a JOIN model_replies m USING (attempt_id)
            JOIN agent_tool_calls c ON c.model_reply_id=m.id
        )
        SELECT 'MODEL_ATTEMPT' AS kind, attempt_id AS id, started_at AS atMs,
               request_id AS subjectId, purpose AS detail, NULL AS outcome, verification_id AS verificationId,
               CASE purpose WHEN 'EXECUTOR' THEN 'executor_turns'
                            WHEN 'VERIFIER' THEN 'verifier_turns' END AS snapshotTable,
               CASE WHEN purpose IN ('EXECUTOR','VERIFIER') THEN turn_id END AS snapshotId,
               attempt_order AS eventOrder
        FROM attempts
        UNION ALL
        SELECT 'MODEL_REPLY', m.id, m.committed_at, a.request_id, a.purpose, NULL, a.verification_id, NULL, NULL,
               m.evidence_sequence
        FROM attempts a JOIN model_replies m USING (attempt_id)
        UNION ALL
        SELECT 'TOOL_ATTEMPT', c.id || '/' || t.attempt_no, t.started_at, c.id, c.tool_name,
               NULL, c.verification_id, NULL, NULL, t.attempt_no
        FROM calls c JOIN agent_tool_attempts t ON t.tool_call_id=c.id
        UNION ALL
        SELECT 'TOOL_RESULT', c.id, r.committed_at, c.id, c.tool_name, r.status || '/' || r.source,
               c.verification_id, NULL, NULL, r.evidence_sequence
        FROM calls c JOIN agent_tool_results r ON r.tool_call_id=c.id
        UNION ALL
        SELECT 'RUN_TERMINAL', id, finished_at, id, NULL, status, NULL, NULL, NULL, NULL
        FROM executor_runs WHERE id=? AND finished_at IS NOT NULL
        ORDER BY atMs, kind, eventOrder, id
    """, run_id, run_id)


def random_recovery(archive, data, trace):
    hits = []
    with closing(metrics.open_trace(trace)) as final:
        for index, hit in enumerate(data["hits"]):
            entry = dict(hit)
            hits.append(entry)
            next_hit = data["hits"][index + 1] if index + 1 < len(data["hits"]) else None
            limit = next_hit["signalAtMs"] if next_hit else float("inf")
            entry["serviceRecoveryMs"] = metrics.duration(hit.get("exitAtMs"), hit.get("readyAtMs"))
            run_id = hit["runId"]
            final_events = run_events(final, run_id)
            entry["runTerminal"] = next((event for event in final_events if event["kind"] == "RUN_TERMINAL"), None)
            snapshot = archive / hit["evidence"] / "before-restart.sqlite"
            if not snapshot.is_file():
                entry["progressStatus"] = "EVIDENCE_MISSING"
                continue
            with closing(metrics.open_trace(snapshot)) as before:
                earlier = {(event["kind"], event["id"]) for event in run_events(before, run_id)}
            events = [event for event in final_events if hit["signalAtMs"] <= event["atMs"] < limit
                      and (event["kind"], event["id"]) not in earlier]
            entry["firstModelAttempt"] = next((event for event in events if event["kind"] == "MODEL_ATTEMPT"), None)
            entry["firstInputSnapshot"] = next((event for event in events if event["snapshotId"]), None)
            entry["firstAction"] = next((event for event in events if event["kind"] != "MODEL_ATTEMPT"), None)
            progress = next((event for event in events if
                             (event["kind"] == "TOOL_RESULT" and event["outcome"].startswith("SUCCESS/"))
                             or event["outcome"] == "COMPLETED"), None)
            entry["firstProgress"] = progress
            entry["progressRecoveryMs"] = metrics.duration(hit.get("exitAtMs"), progress["atMs"] if progress else None)
            if hit.get("runBoundary"):
                entry["progressStatus"] = "RUN_BOUNDARY"
            elif "readyAtMs" not in hit:
                entry["progressStatus"] = "RESTART_NOT_READY"
            elif progress:
                entry["progressStatus"] = "DURABLE_PROGRESS"
            elif next_hit:
                entry["progressStatus"] = "NO_PROGRESS_BEFORE_NEXT_KILL"
            else:
                entry["progressStatus"] = "NO_PROGRESS_OBSERVED"
    return {**data, "hits": hits}


def collect(archive):
    manifest = read_json(archive / "manifest.json")
    result = read_json(archive / "result.json")
    trace_path = archive / "trace.sqlite"
    trace = None
    trace_error = None
    if trace_path.is_file():
        try:
            trace = metrics.collect(trace_path)
        except sqlite3.Error as error:
            trace_error = str(error)
    runs = sorted((run for task in (trace or {}).get("tasks", []) for run in task["runs"]),
                  key=lambda run: run["accepted_order"])
    stages = grades(archive, manifest["case"], result, runs)
    stable = {"accepted": 0, "completed": 0, "p90CompletedMs": None, "longestFinishedMs": None,
              "aborted": [], "unfinished": [], "runs": []}
    sessions = []
    memory = None
    if trace is not None:
        with closing(metrics.open_trace(trace_path)) as db:
            sessions = sessions_in_trace(db)
            stable = run_summary(db, runs, result.get("runNotices", []))
            if manifest["case"]["id"] == "scb-file-backup":
                memory = memory_review(db, archive, stages)
    health = service_health(archive, manifest.get("serviceGenerations", []))
    timing = dict(result.get("timingMs", {}))
    timing["runWindow"] = metrics.duration(runs[0]["accepted_at"], runs[-1]["finished_at"]) if runs else None
    if runs and timing["runWindow"] is None:
        end = next((sample["atMs"] for sample in health["stageSamples"] if sample["event"] == "BEFORE_SHUTDOWN"), None)
        timing["runWindowObservedUntilShutdown"] = metrics.duration(runs[0]["accepted_at"], end)
    return {"trialId": result["trialId"], "profile": result["profile"], "status": result["status"],
            "sessions": sessions, "tasks": len((trace or {}).get("tasks", [])), "timingMs": timing,
            "runStability": stable, "memory": memory, "serviceHealth": health,
            "recovery": recovered(archive, result.get("recovery", {}), trace_path, runs) if trace else result.get("recovery", {}),
            "quality": stages, "traceReadError": trace_error,
            "usage": (trace or {}).get("tokenUsage"), "errors": result["errors"],
            "retainedWorkDirectory": result.get("retainedWorkDirectory")}


def render(report):
    run = report["runStability"]
    recovery = report["recovery"]
    health = report["serviceHealth"]

    def seconds(ms):
        return f"{ms / 1000:.2f} 秒" if ms is not None else "无终态数据"

    memory = report["memory"] or {"rules": [], "taskVersions": []}
    elapsed = report["timingMs"]
    window = (f"Run 观察至收尾 {seconds(elapsed['runWindowObservedUntilShutdown'])}。"
              if elapsed.get("runWindowObservedUntilShutdown") is not None
              else f"Run 窗口 {seconds(elapsed.get('runWindow'))}。")
    output = [f"# 长程试次 {report['trialId']}", "",
              f"{report['profile']} · {report['status']} · {report['tasks']} 个 Task · {len(report['sessions'])} 个 Session",
              "", "| 核对项 | 记录 | 证据 |", "| --- | --- | --- |",
              f"| Run 进展 | 完成 {run['completed']}/{run['accepted']}，中止 {len(run['aborted'])}，"
              f"未终结 {len(run['unfinished'])}，P90 {seconds(run['p90CompletedMs'])}，"
              f"最长已终结 Run {seconds(run['longestFinishedMs'])} | [执行数据](long-report.json) |",
              f"| Task 记忆 | {len(memory['rules'])} 条规则，{len(memory['taskVersions'])} 份相关 Task 版本，正文待复核 |"
              " [原消息、Task 版本与输入位置](long-report.json) |",
              f"| 服务持续可用 | {len(health['generations'])} 代进程，{health['sampleCount']} 次采样，"
              f"采样缺口 {len(health['samplingGaps'])}，采样异常 {len(health['sampleErrors']) + len(health['sampleReadErrors'])} |"
              " [执行数据](long-report.json) |",
              f"| 断点恢复 | {recovery.get('status', '无数据')}，重启 {recovery.get('restarts', 0)} 次 |"
              " [恢复记录](long-report.json) |",
              "| 交付质量 | 各阶段官测和 Verifier 结果见下表 | [结构化结果](long-report.json) |", "",
              f"{window}准备 {seconds(elapsed.get('prepare'))}，判分 {seconds(elapsed.get('grade'))}，"
              f"清理 {seconds(elapsed.get('cleanup'))}。", "",
              "| 完成 Run | 状态 | pytest 通过 / 失败 / 跳过 / 出错 | Verifier |",
              "| --- | --- | --- | --- |"]
    for stage in report["quality"].values():
        counts = stage["graded"]["counts"] if stage["graded"] else None
        score = " / ".join(str(counts[key]) for key in ("passed", "failed", "skipped", "errors")) if counts else "—"
        verifications = stage["verifications"]
        verification = " / ".join({1: "通过", 0: "退回", None: v["status"]}[v["passed"]] for v in verifications) or "—"
        output.append(f"| R{stage['runNumber']} | {stage['status']} | {score} | {verification} |")
    if recovery.get("mode") == "RANDOM_SIGKILL":
        output += ["", "| 中断 | 原 Run | 退出到就绪 | 退出到持久进展 | 进展状态 |",
                   "| --- | --- | --- | --- | --- |"]
        for hit in recovery["hits"]:
            output.append(f"| {hit['number']} | R{hit['runNumber']} | {seconds(hit.get('serviceRecoveryMs'))} | "
                          f"{seconds(hit.get('progressRecoveryMs'))} | {hit.get('progressStatus', '—')} |")
    if usage := report["usage"]:
        total = usage["total"]
        output += ["", f"模型调用 {total['attempts']} 次，重试 {total['retries']} 次，缺结束快照 "
                   f"{total['missing_snapshots']} 次。角色、用途和 token 明细见 [执行数据](long-report.json)。"]
    return "\n".join(output) + "\n"
