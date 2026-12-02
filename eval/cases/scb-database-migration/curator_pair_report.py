"""复算一对 C1 正式整理的阅读、修订、质量信号和供应商用量。"""
import argparse
from collections import Counter
from contextlib import closing
import json
from pathlib import Path
import sqlite3

from curation_probe import review_memory, visible_in_next_input
from paired_curation import read_result
from prepare_case import bench

READS = {"read_task", "read_task_memory"}


def packed(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def read_metrics(calls, sent, before):
    """只计有真实模型尝试的后续输入里已确认送达的成功回执。"""
    keys = set()
    body_chars = 0
    receipt_chars = 0
    counts = Counter()
    edit_args = 0
    edits = []
    submissions = []
    previous_changes = Counter()
    previous_rejected = False
    last_edits = {}
    for call in calls:
        name = call["tool_name"]
        counts[name] += 1
        args = json.loads(call["arguments_json"])
        seen = call["status"] is not None and visible_in_next_input(call, sent.get(call["turn_no"] + 1))
        if name in READS and call["status"] == "SUCCESS" and seen:
            receipt_chars += len(call["output"])
            for item in before:
                scope = item.get("workspace") or "shared"
                marker = (f"topic={item['topic']} scope={scope}\n  何时读取: {item['readWhen']}\n"
                          f"  {item['text']}\n  证据: ")
                if marker in call["output"]:
                    keys.add((scope, item["topic"]))
                    body_chars += len(item["text"])
        if name not in {"edit_task_memory", "submit_task_memory"}:
            continue
        edit_args += len(packed(args))
        entry = {"turn": call["turn_no"], "call": call["id"], "status": call["status"],
                 "argumentChars": len(packed(args)), "resultVisibleNext": seen}
        if call["status"] == "FAILURE":
            entry["reason"] = call["output"]
        if name == "edit_task_memory":
            target = packed([args.get("scope"), args.get("topic")])
            edit = packed(args)
            edits.append({**entry, "kind": args.get("kind"), "topic": args.get("topic"),
                          "sameAsPriorEditOnTarget": last_edits.get(target) == edit,
                          "sinceRejectedSubmission": previous_rejected})
            last_edits[target] = edit
        else:
            changes = Counter(map(packed, args.get("changes", []))) if isinstance(args.get("changes", []), list) else Counter()
            submissions.append({**entry, "changes": changes.total(), "draftRevision": args.get("draftRevision"),
                                "unchangedFromRejectedSubmission":
                                    (previous_changes & changes).total() if previous_rejected else None})
            previous_changes = changes
            previous_rejected = call["status"] == "FAILURE"
    return {"callsByTool": dict(counts), "completeBaselineTopicsRead": sorted(keys),
            "completeBaselineTopicsReadCount": len(keys), "baselineCount": len(before),
            "receivedBaselineBodyChars": body_chars, "receivedReadReceiptChars": receipt_chars,
            "editAndSubmitArgumentChars": edit_args, "edits": edits, "submissions": submissions}


def trial(directory, schema, scripted):
    directory = directory.resolve()
    dbpath = directory / "state/jadecodeii.db"
    output = {"archive": str(directory), "issues": [], "costComparable": False}
    issues = output["issues"]
    try:
        with closing(bench.metrics.open_trace(dbpath)) as db:
            db.execute("BEGIN")
            actual_schema = db.execute("PRAGMA user_version").fetchone()[0]
            output["schema"] = actual_schema
            if actual_schema != schema:
                issues.append(f"Expected v{schema}, got v{actual_schema}")
            groups = bench.metrics.read_token_usage(db)["byProviderModelPurpose"]
            curators = [g for g in groups if g["purpose"] == "CURATOR"]
            usage = bench.metrics.token_usage_totals(g["totals"] for g in curators)
            output["usage"] = usage
            output["knownTokens"] = sum(usage[k] or 0 for k in bench.metrics.TOKEN_FIELDS)
            output["missingFinalUsageAttempts"] = db.execute("""SELECT count(*) FROM model_attempts a
                LEFT JOIN model_attempt_usage u USING(attempt_id) WHERE a.purpose='CURATOR' AND
                (u.input_tokens IS NULL OR u.output_tokens IS NULL OR u.cache_read_tokens IS NULL
                 OR u.cache_write_tokens IS NULL)""").fetchone()[0]
            route = ("scripted", "scripted-model") if scripted else ("opencode-go", "deepseek-v4.1-flash")
            output["routes"] = [[g["provider"], g["model"]] for g in curators]
            if output["routes"] != [list(route)]:
                issues.append("Unexpected Curator route or no model attempt")
            def memory(version):
                return json.loads(db.execute("SELECT memory FROM task_versions WHERE task_id='task-1' AND version=?",
                                             (version,)).fetchone()[0])
            before = memory(36)
            rows = db.execute("SELECT id,base_version,frozen_materials,status,publication_status,published_version,"
                              "started_at,finished_at FROM curator_runs").fetchall()
            if len(rows) != 1:
                issues.append(f"Expected exactly one Curator, found {len(rows)}")
                return output
            run = dict(rows[0])
            output["run"] = run
            sent = {n: json.loads(snapshot) for n, snapshot in db.execute("""SELECT turn_no,input_snapshot
                FROM curator_turns c WHERE curator_run_id=? AND EXISTS
                (SELECT 1 FROM model_attempts a WHERE a.curator_turn_id=c.id)""", (run["id"],))}
            output["attemptedTurns"] = len(sent)
            attempts = db.execute("""SELECT t.turn_no,a.attempt_no,a.started_at,u.finished_at,u.status,
                    u.input_tokens,u.cache_read_tokens,u.cache_write_tokens,u.output_tokens
                FROM curator_turns t JOIN model_attempts a ON t.id=a.curator_turn_id
                LEFT JOIN model_attempt_usage u USING(attempt_id) WHERE t.curator_run_id=?
                ORDER BY t.turn_no,a.attempt_no""", (run["id"],))
            output["attemptsByTurn"] = [dict(a) for a in attempts]
            if not scripted and any(s["options"].get("reasoningEffort") != "high" for s in sent.values()):
                issues.append("Curator reasoning effort differs from the baseline")
            calls = [dict(row) for row in db.execute("""SELECT c.id,c.tool_name,c.provider_call_id,c.arguments_json,
                t.turn_no,r.status,r.output FROM agent_tool_calls c JOIN model_replies m ON m.id=c.model_reply_id
                JOIN curator_turns t ON t.id=m.curator_turn_id LEFT JOIN agent_tool_results r ON r.tool_call_id=c.id
                WHERE t.curator_run_id=? ORDER BY t.turn_no,c.block_index""", (run["id"],))]
            output["behavior"] = read_metrics(calls, sent, before)
            published = (run["status"] == "COMPLETED" and run["publication_status"] == "PUBLISHED"
                         and run["published_version"] == 37)
            output["published"] = published
            if published:
                after = memory(run["published_version"])
                output["literalSignals"] = review_memory(before, after)
                output["originalEvidence2932Topics"] = [i["topic"] for i in after if 2932 in i["evidenceSequences"]]
                output["semanticVerdict"] = "HUMAN_REVIEW_REQUIRED"
            else:
                output["semanticVerdict"] = "NO_PUBLISHED_RESULT"
            output["elapsedMs"] = (run["finished_at"] - run["started_at"]) if run["finished_at"] is not None else None
        # 先保留中止、核验失败或缺用量的试次，再调用正式回放器核对冻结材料和版本归属。
        receipt = bench.read_json(directory / "result.json")
        mode = "scripted" if scripted else "real"
        if receipt.get("mode") != mode or not receipt.get("infraComplete"):
            issues.append("Driver mode or completion is unconfirmed")
        read_result(directory, mode)
        output["costComparable"] = published and not issues and output["missingFinalUsageAttempts"] == 0
    except (OSError, sqlite3.Error, ValueError, KeyError, TypeError, IndexError) as exc:
        issues.append(f"{type(exc).__name__}: {exc}")
    return output


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--old", required=True, type=Path)
    parser.add_argument("--new", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--scripted", action="store_true", help="仅复算固定模型验收归档")
    args = parser.parse_args()
    old, new = trial(args.old, 8, args.scripted), trial(args.new, 9, args.scripted)
    comparable = old["costComparable"] and new["costComparable"]
    data = {"mode": "scripted" if args.scripted else "real", "old": old, "new": new,
            "costComparable": comparable,
            "knownTokenDifference": new["knownTokens"] - old["knownTokens"] if comparable else None,
            "unit": "Unicode code points; baseline bodies count once per delivered read, independent of later history. "
                    "Usage includes all Curator model attempts. Semantic equality requires separate human review."}
    bench.write_json(args.output, data)
    print(f"old={old.get('knownTokens')} new={new.get('knownTokens')} costComparable={comparable}")
    return 0 if comparable else 2


if __name__ == "__main__":
    raise SystemExit(main())
