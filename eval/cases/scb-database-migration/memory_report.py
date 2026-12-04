"""Compare the same SQLite task using archived logical inputs, model usage and official grades."""
import argparse
import json
from collections import Counter
from contextlib import closing
from pathlib import Path

from prepare_case import bench
from pilot import SPEC12, STAGES, candidate_receipts, check_spec12_service, stage_result, verify_j2_baseline
from task_maintenance import snapshot as maintenance_snapshot


RECALL_TOOLS = ("task_memory_search", "search_task_memory", "read_task_memory")
TASK_HEADER = "【Harness Task 自动快照】\n"
TOKEN_FIELDS = bench.metrics.TOKEN_FIELDS


def input_counts(snapshot, schema, run_id, turn_id, versions, workspace):
    """Count Unicode code points in model-visible messages, pairing tool blocks within one input."""
    directories = []
    tools = {}
    exposed = Counter()
    violations = []
    for index, message in enumerate(snapshot["messages"]):
        blocks = message["content"]
        for block in blocks:
            kind = block["type"]
            if (message.get("source") == "HARNESS" and kind == "text"
                    and block["text"].startswith(TASK_HEADER)):
                directories.append((index, block["text"], message.get("taskInjection", {})))
            elif kind == "tool_call":
                tools[block["providerCallId"]] = block["name"]
            elif kind == "tool_result":
                name = tools.pop(block["providerCallId"], None)
                if name in RECALL_TOOLS:
                    exposed[name] += len(block["content"])
    if schema in (8, 9, 10):
        indices = [index for index, _, _ in directories]
        at = snapshot.get("taskDirectoryIndex")
        if indices != ([] if at is None else [at]) or snapshot.get("taskInjectionIndex", at) != at:
            violations.append("directory count or position")
        for _, body, marker in directories:
            version = versions.get((marker.get("taskId"), marker.get("version")))
            if version is None or body != directory_text(version, workspace, schema):
                violations.append("directory differs from its frozen Task version")
    return {"runId": run_id, "turnId": turn_id, "automaticBlocks": len(directories),
            "automaticChars": sum(len(body) for _, body, _ in directories),
            "directoryVersion": directories[-1][2].get("version") if directories else None,
            "recallReceiptCharsInInput": dict(exposed), "violations": violations}


def directory_text(version, workspace, schema=9):
    # Reconstruct exactly the scope-visible routes from persisted data, independent of the request under audit.
    lines = ["【Harness Task 自动快照】",
             f"Task {version['task_id']} 版本 {version['version']}（内容版本 {version['content_version']}）",
             "共享目标:", version["goal"], "共享约束:"]
    lines.extend(["- " + c for c in version["constraints"]] or ["（无）"])
    for scope, heading in ((workspace, f"当前 Workspace ({workspace}):"), (None, "共享记忆:")):
        lines.append(heading)
        lines.extend([f"- [{i['topic']}] {i['readWhen']}" for i in version["memory"]
                      if i["workspace"] == scope] or ["（无）"])
    search = "task_memory_search" if schema == 8 else "search_task_memory"
    lines.extend(["按本目录版本调用 read_task_memory(version, scope, topic) 读取正文和证据。"
                  f"scope 填 shared 或 Workspace 绝对路径。可用 {search}(query) 搜索正文。",
                  "【Harness Task 自动快照结束】"])
    return "\n".join(lines)


def memory_trace(db, schema):
    versions = {}
    growth = []
    for raw in db.execute("SELECT * FROM task_versions ORDER BY created_order"):
        version = dict(raw)
        for key in ("memory", "constraints"):
            version[key] = json.loads(version[key])
        versions[version["task_id"], version["version"]] = version
        items = version["memory"]
        growth.append({"task": version["task_id"], "version": version["version"], "items": len(items),
                       "bodyChars": sum(len(i["text"]) for i in items),
                       "readWhenChars": sum(len(i.get("readWhen", "")) for i in items)})
    turns = []
    for row in db.execute("""
            SELECT r.id AS run_id, r.session_id, s.workspace_path, t.id AS turn_id, t.turn_no, t.input_snapshot
            FROM executor_turns t JOIN executor_runs r ON r.id=t.executor_run_id
            JOIN sessions s ON s.id=r.session_id
            WHERE EXISTS (SELECT 1 FROM model_attempts a WHERE a.executor_turn_id=t.id AND a.purpose='EXECUTOR')
            ORDER BY r.accepted_order,t.turn_no"""):
        turn = input_counts(json.loads(row["input_snapshot"]), schema, row["run_id"], row["turn_id"],
                            versions, row["workspace_path"])
        turns.append(dict(turn, sessionId=row["session_id"], turnNumber=row["turn_no"]))
    calls = []
    for row in db.execute("""
            SELECT t.executor_run_id AS runId, t.id AS turnId, c.id AS callId, c.tool_name AS tool,
                   c.arguments_json, u.status, length(u.output) AS resultChars
            FROM agent_tool_calls c JOIN model_replies m ON m.id=c.model_reply_id
            JOIN executor_turns t ON t.id=m.executor_turn_id
            LEFT JOIN agent_tool_results u ON u.tool_call_id=c.id
            WHERE c.tool_name IN ('task_memory_search','search_task_memory','read_task_memory') ORDER BY t.created_at,c.block_index"""):
        call = dict(row)
        call["arguments"] = json.loads(call.pop("arguments_json"))
        calls.append(call)
    failed_submissions = bench.metrics.rows(db, """
            SELECT m.curator_turn_id AS turnId,c.id AS callId,u.output AS reason
            FROM agent_tool_calls c JOIN model_replies m ON m.id=c.model_reply_id
            JOIN agent_tool_results u ON u.tool_call_id=c.id
            WHERE m.curator_turn_id IS NOT NULL AND c.tool_name='submit_task_memory' AND u.status!='SUCCESS'""")
    return {"growth": growth, "turns": turns, "recallCalls": calls, "failedCuratorSubmissions": failed_submissions,
            "logicalInputs": len(turns), "inputsWithoutTask": sum(t["automaticBlocks"] == 0 for t in turns),
            "automaticChars": sum(t["automaticChars"] for t in turns),
            "recallReceiptCharsInInputs": {name: sum(t["recallReceiptCharsInInput"].get(name, 0) for t in turns)
                                           for name in RECALL_TOOLS},
            "turnsWithDirectoryViolation": [t["turnId"] for t in turns if t["violations"]]}


def archived_grades(directory, result, manifest):
    grades = {}
    for stage, expected in STAGES:
        card = stage_result(directory, result, stage, expected)
        if card["status"] in ("PASSED", "FAILED"):
            folder = directory / ("grader" if stage == "final" else f"checkpoints/{stage}")
            grade = bench.read_json(folder / "summary.json")
            if grade["imageId"] != manifest["case"]["provenance"]["gradingImageId"]:
                raise ValueError(f"{directory.name}/{stage}: grading image mismatch")
            card["cases"] = grade["cases"]
        grades[stage] = card
    return grades


def verify_drain(directory, maintenance):
    """Cross-check a successful drain against the archived service database before comparing costs."""
    if maintenance["status"] != "DRAINED":
        return
    result = bench.read_json(directory / "result.json")
    if len(result["runs"]) != 20:
        raise ValueError("Reported successful drain before R20")
    persisted = maintenance_snapshot(directory / "trace.sqlite", result["taskId"], result["runs"], {})
    final = maintenance["final"]
    for key in ("runId", "runStatus", "runFinishedAtMs", "taskVersion", "coverage", "usage", "usageAtRunEnd",
                "atRunTransition", "pendingRollouts", "pendingNotes", "activeCurators", "unresolvedFailures", "drained"):
        if persisted[key] != final[key]:
            raise ValueError(f"Drain receipt differs from trace: {key}")
    terminal = maintenance["terminal"]
    expected_tail = {k: count - persisted["usageAtRunEnd"][k] for k, count in persisted["usage"].items()}
    if (not persisted["drained"] or terminal["runId"] != persisted["runId"]
            or terminal["runFinishedAtMs"] != persisted["runFinishedAtMs"]
            or terminal["usageAtRunEnd"] != persisted["usageAtRunEnd"]
            or terminal["atRunTransition"] != persisted["atRunTransition"]
            or expected_tail != maintenance["tailUsage"]):
        raise ValueError("R20 terminal or tail cost differs from service trace")


def summarize(directory):
    directory = directory.resolve()
    manifest = bench.read_json(directory / "manifest.json")
    result = bench.read_json(directory / "result.json")
    if manifest["trialId"] != result["trialId"]:
        raise ValueError(f"{directory}: trial mismatch")
    case = manifest["case"]
    config = manifest["effectiveServiceConfig"]
    with closing(bench.metrics.open_trace(directory / "trace.sqlite")) as db:
        schema = db.execute("PRAGMA user_version").fetchone()[0]
        service_source = db.execute("SELECT model_source FROM service_state").fetchone()[0]
        users = bench.metrics.rows(db, """
            SELECT r.id, r.session_id, r.run_no, r.status, m.body, r.accepted_at, r.finished_at
            FROM executor_runs r JOIN session_input_messages m ON m.original_executor_run_id=r.id
            WHERE m.source='USER' ORDER BY r.accepted_order,m.message_no""")
        expected = ["/goal " + prompt for session in case["sessions"] for prompt in session]
        session_run_numbers = [i for prompts in case["sessions"] for i in range(1, len(prompts) + 1)]
        if ([u["body"] for u in users] != expected[:len(users)]
                or [u["run_no"] for u in users] != session_run_numbers[:len(users)]
                or [u["session_id"] for u in users] != [r["sessionId"] for r in result["runs"]]
                or [u["id"] for u in users] != [r["runId"] for r in result["runs"]]
                or [u["status"] for u in users] != [r.get("status") for r in result["runs"]]):
            raise ValueError(f"{directory.name}: user messages or Run receipts differ from the trace")
        memory = memory_trace(db, schema)
        usage = bench.metrics.read_token_usage(db)
        boundary = None
        if len(users) == 20 and users[-1]["status"] == "COMPLETED":
            # A reply already in flight may deliver usage after R20. Use the same cutoff for v7 and v8.
            end = users[-1]["finished_at"]
            observed = db.execute("""
                SELECT count(*) AS attemptsAtEnd, count(u.attempt_id) AS endRecordsAtEnd,
                       count(*) FILTER (WHERE u.input_tokens IS NOT NULL AND u.output_tokens IS NOT NULL
                          AND u.cache_read_tokens IS NOT NULL AND u.cache_write_tokens IS NOT NULL) AS completeUsageAtEnd,
                       sum(coalesce(u.input_tokens,0)+coalesce(u.cache_read_tokens,0)
                           +coalesce(u.cache_write_tokens,0)+coalesce(u.output_tokens,0)) AS knownTokensAtEnd
                FROM model_attempts a LEFT JOIN model_attempt_usage u ON u.attempt_id=a.attempt_id AND u.finished_at<=?
                WHERE a.started_at<=?""", (end, end)).fetchone()
            boundary = {"finishedAtMs": end, **dict(observed)}
    totals = usage["total"]
    complete_usage = all(totals["reported_attempts"][f] == totals["attempts"] for f in TOKEN_FIELDS)
    known = sum(totals[f] or 0 for f in TOKEN_FIELDS)
    complete = len(users) == 20 and all(u["status"] == "COMPLETED" for u in users)
    routes = [{"provider": g["provider"], "model": g["model"]} for g in usage["byProviderModelPurpose"]
              if g["purpose"] == "EXECUTOR"]
    return {"trialId": result["trialId"], "schema": schema, "modelSource": config["model"]["type"],
            "serviceCommit": manifest["jadecodeCommit"], "serviceWorktreeDirty": manifest["jadecodeWorktreeDirty"],
            "execution": config["execution"], "reasoningEffort": config["model"].get("reasoningEffort"),
            "userMessagesSha256": bench.json_digest(case["sessions"]), "workerImage": config["defaultSandboxImage"],
            "serviceModelSource": service_source, "executorRoutes": routes, "atR20Terminal": boundary,
            "completed": complete, "usageComplete": complete_usage, "knownTokens": known,
            "runWindowMs": users[-1]["finished_at"] - users[0]["accepted_at"] if complete else None,
            "runsCompleted": sum(u["status"] == "COMPLETED" for u in users), "status": result["status"],
            "provenance": case["provenance"], "usage": usage, "memory": memory, "errors": result["errors"],
            "stages": archived_grades(directory, result, manifest), "candidates": candidate_receipts(directory)}


def comparison_window(directory, maintenance, historical=False):
    """Use the R20 transaction and the same wall-clock cutoff; retain the actual state observation time."""
    terminal = maintenance.get("terminal")
    if not terminal:
        return {"status": "R20_NOT_REACHED"}
    result = bench.read_json(directory / "result.json")
    actual = maintenance_snapshot(directory / "trace.sqlite", result["taskId"], result["runs"], {})
    start = actual["atRunTransition"]
    if terminal["atRunTransition"] != start or terminal["usageAtRunEnd"] != start["usage"]:
        raise ValueError("R20 receipt differs from the persisted transition")
    end = start["runFinishedAtMs"]
    cutoff = end + 300_000
    point = maintenance.get("final" if historical else "comparison")
    report = {"status": maintenance["status"], "r20": start, "offsetSeconds": 300, "cutoffMs": cutoff,
              "at300s": None, "maintenanceAtObservation": None, "post300sKnownTokens": None}
    with closing(bench.metrics.open_trace(directory / "trace.sqlite")) as db:
        covered, = db.execute("SELECT covered_history FROM task_versions WHERE task_id=? AND version=?",
                              (result["taskId"], start["taskVersion"])).fetchone()
        report["r20"] = dict(start, coveredHistory=json.loads(covered))
        if not point:
            if maintenance["status"] in ("DRAINED", "PENDING"):
                raise ValueError("Missing 300 second comparison receipt")
            return report
        final = maintenance["final"]
        if not final or not end <= point["observedAtMs"] <= final["observedAtMs"]:
            raise ValueError("R20+300s observation is outside the actual observation window")
        if point["observedAtMs"] < cutoff and (maintenance["status"] != "DRAINED" or point != final):
            raise ValueError("An early comparison observation requires a confirmed final drain")
        if (point["runFinishedAtMs"] != end or point["atRunTransition"] != start
                or point["observedAtMs"] < cutoff and not point["drained"]):
            raise ValueError("R20+300s observation missing or taken too early")
        # Historical J2 polled 199 ms after its deadline. Account tokens by trace timestamps
        # and keep the polled coverage/backlog separately. Early drains have zero additional work.
        usage = usage_at(db, cutoff)
    report["at300s"] = usage
    report["maintenanceAtObservation"] = {k: point[k] for k in (
        "observedAtMs", "taskVersion", "coverage", "pendingRollouts", "pendingNotes", "activeCurators", "drained")}
    report["maintenanceAtObservation"]["offsetMs"] = point["observedAtMs"] - end
    report["post300sKnownTokens"] = final["usage"]["knownTokens"] - usage["knownTokens"]
    report["post300sObservationMs"] = max(0, final["observedAtMs"] - cutoff)
    return report


def usage_at(db, cutoff):
    sums = ", ".join(f"coalesce(sum(u.{field}),0) AS {field}" for field in TOKEN_FIELDS)
    missing = " OR ".join(f"u.{field} IS NULL" for field in TOKEN_FIELDS)
    row = dict(db.execute(f"""
        SELECT count(*) AS attempts, count(u.attempt_id) AS ended,
               count(*) FILTER (WHERE {missing}) AS missingFinalUsage, {sums}
        FROM model_attempts a LEFT JOIN model_attempt_usage u
            ON a.attempt_id=u.attempt_id AND u.finished_at<=? WHERE a.started_at<=?
        """, (cutoff, cutoff)).fetchone())
    row["knownTokens"] = sum(row[key] for key in TOKEN_FIELDS)
    return row


def write_comparison(trial: Path, baseline: Path, output: Path):
    trial, baseline = trial.resolve(), baseline.resolve()
    plan = bench.read_json(trial.parent / "plan.json")
    if (bench.file_digest(baseline / "trace.sqlite") != plan["baselineTraceSha256"]
            or bench.file_digest(baseline / "result.json") != plan["baselineResultSha256"]):
        raise ValueError("Historical J1 trace or result differs from the recorded baseline")
    mode = plan["mode"]
    spec12 = plan["trials"] == ["J3"]
    if spec12:
        verify_j2_baseline(baseline)
    old, new = summarize(baseline), summarize(trial)
    if spec12:
        if ((old["trialId"], old["schema"], new["trialId"], new["schema"]) != ("J2", 8, "J3", 9)
                or plan.get("comparisonSeconds") != 300 or plan.get("serviceSourceRevision") != SPEC12
                or new["serviceCommit"] != plan["serviceCommit"]):
            raise ValueError("Expected historical v8 J2 and a Spec 12 v9 J3 trial")
        check_spec12_service(new["serviceCommit"])
    elif old["schema"] != 7 or new["schema"] not in {8, 9, 10}:
        raise ValueError("Expected matching SQLite migration inputs on v7 and v8/v9")
    if old["provenance"] != new["provenance"]:
        raise ValueError("Database migration provenance differs")
    if any(old[key] != new[key] for key in ("execution", "userMessagesSha256", "workerImage")):
        raise ValueError("Execution budget, prompt list or worker image differs from J1")
    if mode not in ("scripted", "real") or (new["modelSource"] == "deepseek") != (mode == "real"):
        raise ValueError("Trial model source disagrees with mode")
    if mode == "scripted" and not new["serviceModelSource"].startswith("script:"):
        raise ValueError("Fixed trial lacks a scripted service trace")
    if mode == "real" and (old["modelSource"] != new["modelSource"] or old["executorRoutes"] != new["executorRoutes"]
                           or old["serviceModelSource"] != new["serviceModelSource"]
                           or old["reasoningEffort"] != new["reasoningEffort"]):
        raise ValueError("Historical and new provider/model differ")
    changes = {}
    comparable_grades = True
    for stage, _ in STAGES:
        before, after = old["stages"][stage].get("cases"), new["stages"][stage].get("cases")
        if before is None or after is None:
            comparable_grades = False
            continue
        if before.keys() != after.keys():
            raise ValueError(f"{stage}: official case IDs changed")
        changes[stage] = {"regressions": sorted(k for k in before if before[k] == "passed" and after[k] == "failed"),
                          "improvements": sorted(k for k in before if before[k] == "failed" and after[k] == "passed")}
    maintenance = bench.read_json(trial / "task-maintenance.json")
    verify_drain(trial, maintenance)
    within = None
    change = None
    interval = None if spec12 else bench.read_json(baseline.parent / "plan.json")["historical"]["interval"]
    observed_directory = any(turn["automaticBlocks"] for turn in new["memory"]["turns"])
    if (not spec12 and mode == "real" and new["completed"] and old["completed"] and new["usageComplete"] and old["usageComplete"]
            and comparable_grades and maintenance["status"] == "DRAINED" and observed_directory
            and not new["memory"]["turnsWithDirectoryViolation"]):
        within = interval[0] <= new["knownTokens"] <= interval[1]
        change = (new["knownTokens"] / old["knownTokens"] - 1) * 100
    data = {"mode": mode, "baseline": old, "trial": new, "taskMaintenance": maintenance,
            "knownTokensDifferencePercent": change, "historicalBudgetInterval": interval,
            "withinHistoricalBudget": within, "gradeChanges": changes, "allStagesComparable": comparable_grades,
            "baselineTail": "No separate post-R20 drain receipt exists for J1. Its archived total includes only recorded usage.",
            "units": "Task text and visible recall results count Unicode code points per logical Executor input. "
                     "Model usage counts each attempt. Token totals include input, cache reads, cache writes and output."}
    if spec12:
        old_maintenance = bench.read_json(baseline / "task-maintenance.json")
        verify_drain(baseline, old_maintenance)
        data.pop("baselineTail")
        data["matchedWindows"] = {"baseline": comparison_window(baseline, old_maintenance, historical=True),
                                  "trial": comparison_window(trial, maintenance)}
        # J2 had a pending Curator after 300 s. Report known sums even with incomplete usage,
        # but give a percentage only when both sides have all usage at the corresponding boundary.
        windows = data["matchedWindows"]
        differences = {}
        for key in ("r20", "at300s"):
            pair = [windows[side].get(key) for side in ("baseline", "trial")]
            if key == "r20":
                pair = [point["usage"] if point else None for point in pair]
            old_use, new_use = pair
            if mode == "real" and new["completed"] and old_use and new_use:
                known = new_use["knownTokens"] - old_use["knownTokens"]
                complete = not old_use["missingFinalUsage"] and not new_use["missingFinalUsage"]
                differences[key] = {"knownTokenDelta": known, "usageComplete": complete,
                                    "percent": 100 * known / old_use["knownTokens"]
                                    if complete and old_use["knownTokens"] else None}
        windows["differences"] = differences
    bench.write_json(output, data)
    return data


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--trial", required=True, type=Path)
    parser.add_argument("--baseline", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    write_comparison(args.trial, args.baseline, args.output)
